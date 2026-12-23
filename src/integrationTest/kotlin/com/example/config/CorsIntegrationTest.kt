package com.example.config

import com.example.IntegrationTestBase
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication

private const val LISTS = "/api/v1/todo-lists"

class CorsIntegrationTest : IntegrationTestBase({
    listOf("http://localhost:5173", "https://localhost:5173").forEach { origin ->
        test("a preflight from $origin is answered with credentials, before the session check") {
            val response = createTestClient().options(LISTS) {
                header(HttpHeaders.Origin, origin)
                header(HttpHeaders.AccessControlRequestMethod, "POST")
                header(HttpHeaders.AccessControlRequestHeaders, "content-type")
            }

            assertSoftly(response) {
                status shouldBe HttpStatusCode.NoContent
                headers[HttpHeaders.AccessControlAllowOrigin] shouldBe origin
                headers[HttpHeaders.AccessControlAllowCredentials] shouldBe "true"
                headers[HttpHeaders.AccessControlAllowMethods] shouldBe "GET, HEAD, POST, PUT, DELETE"
                headers[HttpHeaders.AccessControlAllowHeaders] shouldBe "Content-Type, Authorization"
            }
        }
    }

    test("an allowed origin's request carries CORS headers") {
        val response = createAuthenticatedTestClient().get(LISTS) {
            header(HttpHeaders.Origin, "http://localhost:5173")
        }

        assertSoftly(response) {
            status shouldBe HttpStatusCode.OK
            headers[HttpHeaders.AccessControlAllowOrigin] shouldBe "http://localhost:5173"
            headers[HttpHeaders.AccessControlAllowCredentials] shouldBe "true"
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

    test("with no hosts configured, no origin gets CORS headers") {
        testApplication {
            application {
                configureCors(CorsConfig(allowedHosts = ""))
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
})
