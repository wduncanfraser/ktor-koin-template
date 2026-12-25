package com.example.config

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.apache5.Apache5
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.logs.LoggerProvider
import io.opentelemetry.api.metrics.MeterProvider
import io.opentelemetry.api.trace.TracerProvider
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.instrumentation.ktor.v3_0.KtorClientTelemetry
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import kotlin.time.Duration.Companion.seconds

private val REQUEST_TIMEOUT = 10.seconds
private val CONNECT_TIMEOUT = 5.seconds

val httpClientModule = module {
    single<HttpClient> { outboundHttpClient(Apache5.create(), get()) }
}

/** The client for outbound HTTP calls (Discord OAuth), on [engine]. */
internal fun outboundHttpClient(engine: HttpClientEngine, openTelemetry: OpenTelemetry) = HttpClient(engine) {
    // Traces each call without sending the trace context: Discord is a third party, with no use for the service's
    // trace ids or baggage.
    install(KtorClientTelemetry) {
        setOpenTelemetry(withoutPropagation(openTelemetry))
    }
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true })
    }
    // A sign-in or session refresh waits at most this long for Discord.
    install(HttpTimeout) {
        requestTimeoutMillis = REQUEST_TIMEOUT.inWholeMilliseconds
        connectTimeoutMillis = CONNECT_TIMEOUT.inWholeMilliseconds
    }
}

/** [openTelemetry]'s tracing, metrics and logs, with propagators that put nothing on outgoing requests. */
private fun withoutPropagation(openTelemetry: OpenTelemetry): OpenTelemetry = object : OpenTelemetry {
    override fun getTracerProvider(): TracerProvider = openTelemetry.tracerProvider

    override fun getMeterProvider(): MeterProvider = openTelemetry.meterProvider

    override fun getLogsBridge(): LoggerProvider = openTelemetry.logsBridge

    override fun getPropagators(): ContextPropagators = ContextPropagators.noop()
}
