package com.example.config

import com.example.core.authorization.OpenFgaAuthorizationService
import com.sksamuel.cohort.HealthCheckRegistry
import com.sksamuel.cohort.endpoints.cohort
import com.sksamuel.cohort.logback.LogbackManager
import com.sksamuel.cohort.micrometer.CohortMetrics
import com.sksamuel.cohort.threads.ThreadDeadlockHealthCheck
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.config.property
import io.ktor.server.engine.*
import io.ktor.server.metrics.micrometer.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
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

/** The management server, started by [configureMonitoring]. */
val ManagementServerKey = AttributeKey<EmbeddedServer<*, *>>("ManagementServer")

/**
 * Installs request ids, call logging and request metrics, and starts the management server on [managementPort]
 * (`server.managementPort`): `/health/live`, `/health/ready`, `/metrics` and Cohort's `/cohort/logging`. It's a
 * server of its own, apart from the API's port, so exposing the API never exposes them, and it has none of the API's
 * plugins: probes and scrapes aren't traced, logged or counted as requests. It stops when the application does.
 */
fun Application.configureMonitoring(managementPort: Int = property<Int>("server.managementPort")) {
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

    // Cohort runs the checks periodically in the background; the default pool is the right home for
    // that and nothing needs to swap it out.
    // Liveness: only the process itself, so a dependency outage never gets the service restarted.
    @Suppress("InjectDispatcher")
    val liveChecks = HealthCheckRegistry(Dispatchers.Default) {
        register(ThreadDeadlockHealthCheck())
    }
    // Readiness: not ready until Postgres, Redis and OpenFGA answer (the service starts while they're down).
    @Suppress("InjectDispatcher")
    val readyChecks = HealthCheckRegistry(Dispatchers.Default) {
        register(PostgresHealthCheck(dsl))
        register(RedisHealthCheck(redisConnection))
        register(OpenFgaHealthCheck(openFga))
    }

    install(MicrometerMetrics) {
        registry = prometheusRegistry
    }

    // Bind our health checks to prometheus so we get metrics on failing checks
    CohortMetrics(liveChecks).bindTo(prometheusRegistry)
    CohortMetrics(readyChecks).bindTo(prometheusRegistry)
    // Bind R2DBC connection pool gauges to Prometheus
    pool.bindTo(prometheusRegistry)

    val management = embeddedServer(Netty, configure = { connector { port = managementPort } }) {
        routing {
            cohort {
                logManager = LogbackManager
                healthcheck("/health/live", liveChecks)
                healthcheck("/health/ready", readyChecks)
            }
            get("/metrics") {
                call.respond(prometheusRegistry.scrape())
            }
        }
    }
    management.start(wait = false)
    attributes.put(ManagementServerKey, management)
    // On SIGTERM, its own shutdown hook stops it alongside the API's.
    monitor.subscribe(ApplicationStopped) { management.stop() }
}
