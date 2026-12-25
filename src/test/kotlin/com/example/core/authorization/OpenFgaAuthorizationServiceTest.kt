package com.example.core.authorization

import com.example.config.OpenFgaConfig
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.context.propagation.TextMapPropagator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class OpenFgaAuthorizationServiceTest : FunSpec({
    test("a failed call isn't retried, so it takes at most one timeout") {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                requests.incrementAndGet()
                exchange.sendResponseHeaders(SERVICE_UNAVAILABLE, -1)
                exchange.close()
            }
            start()
        }
        try {
            val service = OpenFgaAuthorizationService(
                OpenFgaConfig(apiUrl = "http://127.0.0.1:${server.address.port}", storeName = "todo", storeId = null),
                OpenTelemetry.noop().getTracer("test"),
                TextMapPropagator.noop(),
            )

            shouldThrowAny { service.ping() }

            requests.get() shouldBe 1
        } finally {
            server.stop(0)
        }
    }
})

private const val SERVICE_UNAVAILABLE = 503
