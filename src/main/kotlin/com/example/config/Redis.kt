package com.example.config

import io.ktor.server.application.*
import io.ktor.server.config.*
import com.example.authn.connectedTo
import com.sksamuel.cohort.HealthCheck
import com.sksamuel.cohort.HealthCheckResult
import io.lettuce.core.ClientOptions
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.coroutines
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.metrics.MicrometerCommandLatencyRecorder
import io.lettuce.core.metrics.MicrometerOptions
import io.lettuce.core.resource.ClientResources
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.lettuce.v5_1.LettuceTelemetry
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.ktor.ext.inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

fun Application.redisModule(): Module {
    val redisConfig: RedisConfig = property("redis")
    return redisModule(redisConfig)
}

fun Application.redisModule(redisConfig: RedisConfig) = module {
    single<RedisClient> { buildRedisClient(redisConfig) }
    single<StatefulRedisConnection<String, String>> { get<RedisClient>().connect() }
}

private val CONNECT_TIMEOUT = 5.seconds

/** How long a command waits for Redis to answer. Lettuce's default is 60 s, long enough to pile up requests. */
private val COMMAND_TIMEOUT = 2.seconds

/**
 * Ready when Redis answers a PING within [timeout]. Opens the connection if it isn't yet, so it also tells whether
 * Redis has been reachable since startup.
 */
@OptIn(ExperimentalLettuceCoroutinesApi::class)
class RedisHealthCheck(
    private val connection: Lazy<StatefulRedisConnection<String, String>>,
    private val timeout: Duration = 2.seconds,
    override val name: String = "redis",
) : HealthCheck {
    override suspend fun check(): HealthCheckResult = runCatching {
        withTimeout(timeout) { connectedTo(connection).coroutines().ping() }
    }.fold(
        onSuccess = { HealthCheckResult.healthy("Redis answered") },
        onFailure = { HealthCheckResult.unhealthy("Redis didn't answer", it) },
    )
}

@Serializable
data class RedisConfig(
    val host: String,
    val port: Int,
    val password: String?,
)

fun Application.buildRedisClient(redisConfig: RedisConfig): RedisClient {
    val prometheusRegistry by inject<PrometheusMeterRegistry>()
    val openTelemetry by inject<OpenTelemetry>()

    val redisUri = RedisURI.Builder
        .redis(redisConfig.host, redisConfig.port)
        .apply {
            redisConfig.password?.let {
                withPassword(it.toCharArray())
            }
        }
        .build()

    val micrometerOptions = MicrometerOptions.builder()
        .histogram(false)
        .build()

    val clientResources = ClientResources.builder()
        .commandLatencyRecorder(MicrometerCommandLatencyRecorder(prometheusRegistry, micrometerOptions))
        // Emit a client span per Redis command, parented to the current request span.
        .tracing(LettuceTelemetry.create(openTelemetry).createTracing())
        .build()

    return RedisClient.create(clientResources, redisUri).apply {
        options = ClientOptions.builder()
            .autoReconnect(true)
            .pingBeforeActivateConnection(true)
            // Bounds how long a request waits for the first connection while Redis is down.
            .socketOptions(SocketOptions.builder().connectTimeout(CONNECT_TIMEOUT.toJavaDuration()).build())
            .timeoutOptions(TimeoutOptions.enabled(COMMAND_TIMEOUT.toJavaDuration()))
            // While the connection is down, fail commands at once instead of queueing them until it's back.
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build()
    }
}
