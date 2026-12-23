package com.example.config

import com.sksamuel.cohort.Cohort
import com.example.core.authorization.OpenFgaAuthorizationService
import com.sksamuel.cohort.HealthCheckRegistry
import com.sksamuel.cohort.logback.LogbackManager
import com.sksamuel.cohort.micrometer.CohortMetrics
import com.sksamuel.cohort.threads.ThreadDeadlockHealthCheck
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.metrics.micrometer.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.lettuce.core.api.StatefulRedisConnection
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.r2dbc.pool.ConnectionPool
import kotlinx.coroutines.Dispatchers
import org.jooq.DSLContext
import org.koin.dsl.module
import org.koin.ktor.ext.inject

private const val CALL_ID_LENGTH = 32
private const val MAX_INCOMING_CALL_ID_LENGTH = 128

/** `+/=` keep base64 ids from proxies. */
private const val INCOMING_CALL_ID_CHARS =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._+/=-"

val monitoringModule = module {
    single<PrometheusMeterRegistry> { PrometheusMeterRegistry(PrometheusConfig.DEFAULT) }
}

fun Application.configureMonitoring() {
    val prometheusRegistry by inject<PrometheusMeterRegistry>()
    val pool by inject<ConnectionPool>()
    val dsl by inject<DSLContext>()
    val redisConnection = inject<StatefulRedisConnection<String, String>>()
    val openFga by inject<OpenFgaAuthorizationService>()

    install(CallId) {
        header(HttpHeaders.XRequestId)
        generate(CALL_ID_LENGTH, "0123456789abcdef")
        // An incoming id is kept only if it's safe to log and echo back; otherwise one is generated.
        verify { id -> id.length in 1..MAX_INCOMING_CALL_ID_LENGTH && id.all { it in INCOMING_CALL_ID_CHARS } }
    }

    install(CallLogging) {
        callIdMdc("request_id")
        // Logs are JSON: ANSI colour codes would end up inside the message field.
        disableDefaultColors()
    }

    // Health checks for health endpoint
    // Cohort runs the checks periodically in the background; the default pool is the right home for
    // that and nothing needs to swap it out.
    @Suppress("InjectDispatcher")
    val healthChecks = HealthCheckRegistry(Dispatchers.Default) {
        // Not ready until Postgres answers: the service starts while it's down
        register(PostgresHealthCheck(dsl))
        // Nor until Redis and OpenFGA answer: the service starts while they're down too
        register(RedisHealthCheck(redisConnection))
        register(OpenFgaHealthCheck(openFga))
        // Ensure threads aren't deadlocked
        register(ThreadDeadlockHealthCheck())
    }

    install(Cohort) {
        logManager = LogbackManager

        // Health checks
        healthcheck("/health", healthChecks)
    }

    install(MicrometerMetrics) {
        registry = prometheusRegistry
    }

    // Bind our health checks to prometheus so we get metrics on failing checks
    CohortMetrics(healthChecks).bindTo(prometheusRegistry)
    // Bind R2DBC connection pool gauges to Prometheus
    pool.bindTo(prometheusRegistry)

    routing {
        get("/metrics") {
            call.respond(prometheusRegistry.scrape())
        }
    }
}
