package com.example.config

import com.example.core.authorization.traceContextInjector
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.request.get
import io.ktor.http.Headers
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpRequest

private const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
private const val SPAN_ID = "00f067aa0ba902b7"

class OutboundTraceContextTest : FunSpec({
    val openTelemetry = OpenTelemetry.propagating(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
    // The caller's span: what a request handler has made current when it calls OpenFGA or Discord.
    val span = Span.wrap(SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault()))

    test("OpenFGA requests carry the current trace context") {
        val request = HttpRequest.newBuilder(URI("http://openfga.test/stores"))

        span.makeCurrent().use {
            traceContextInjector(openTelemetry.propagators.textMapPropagator).accept(request)
        }

        request.build().headers().firstValue("traceparent").orElse(null) shouldBe "00-$TRACE_ID-$SPAN_ID-01"
    }

    test("Discord requests carry no trace context") {
        var sent: Headers? = null
        val client = outboundHttpClient(MockEngine { request -> sent = request.headers; respondOk() }, openTelemetry)

        withContext(span.asContextElement()) { client.get("https://discord.test/api/users/@me") }

        val headers = sent.shouldNotBeNull()
        headers["traceparent"].shouldBeNull()
        headers["baggage"].shouldBeNull()
    }
})
