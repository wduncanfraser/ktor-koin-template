package com.example.config

import com.example.IntegrationTestBase
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication

private const val LISTS = "/api/v1/todo-lists"

class CorsIntegrationTest : IntegrationTestBase({
    test("a preflight from an allowed origin is answered with credentials, before the session check") {
        val response = createTestClient().options(LISTS) {
            header(HttpHeaders.Origin, "http://localhost:5173")
            header(HttpHeaders.AccessControlRequestMethod, "PUT")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type, if-match")
        }

        assertSoftly(response) {
            status shouldBe HttpStatusCode.NoContent
            headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "http://localhost:5173"
            headers[HttpHeaders.AccessControlAllowCredentials] shouldBe "true"
            headers[HttpHeaders.AccessControlAllowMethods] shouldBe "GET, HEAD, POST, PUT, DELETE"
            headers[HttpHeaders.AccessControlAllowHeaders] shouldBe
                "Content-Type, Authorization, If-Match, Idempotency-Key, X-Request-ID"
        }
    }

    test("the same host over the other scheme isn't allowed") {
        val response = createTestClient().options(LISTS) {
            header(HttpHeaders.Origin, "https://localhost:5173")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
        }

        response.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null
    }

    test("an allowed origin's request carries CORS headers") {
        val response = createAuthenticatedTestClient().get(LISTS) {
            header(HttpHeaders.Origin, "http://localhost:5173")
        }

        assertSoftly(response) {
            status shouldBe HttpStatusCode.OK
            headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "http://localhost:5173"
            headers[HttpHeaders.AccessControlAllowCredentials] shouldBe "true"
            headers[HttpHeaders.AccessControlExposeHeaders] shouldBe "ETag, X-Request-ID"
        }
    }

    test("a disallowed origin is served without CORS headers") {
        val client = createAuthenticatedTestClient()

        val preflight = client.options(LISTS) {
            header(HttpHeaders.Origin, "https://evil.example")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
        }
        val request = client.get(LISTS) { header(HttpHeaders.Origin, "https://evil.example") }

        assertSoftly {
            preflight.status shouldBe HttpStatusCode.NoContent
            preflight.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null
            request.status shouldBe HttpStatusCode.OK
            request.headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null
        }
    }

    test("with no origins configured, no origin gets CORS headers") {
        testApplication {
            application {
                configureCors(CorsConfig(allowedOrigins = ""))
                routing { get("/") { call.respondText("ok") } }
            }

            val response = client.get("/") { header(HttpHeaders.Origin, "http://localhost:5173") }

            assertSoftly(response) {
                status shouldBe HttpStatusCode.OK
                headers[HttpHeaders.AccessControlAllowOrigin] shouldBe null
                headers[HttpHeaders.AccessControlAllowCredentials] shouldBe null
            }
        }
    }

    listOf("localhost:5173", "https://*.example.com", "https://app.example.com/").forEach { origin ->
        test("refuses to start with \"$origin\", which isn't an origin") {
            shouldThrow<IllegalArgumentException> {
                testApplication {
                    application { configureCors(CorsConfig(allowedOrigins = origin)) }
                    startApplication()
                }
            }.message shouldContain "CORS_ALLOWEDORIGINS"
        }
    }
})
