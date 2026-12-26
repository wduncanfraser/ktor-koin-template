package com.example.config

import com.example.IntegrationTestBase
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlin.time.Duration.Companion.seconds

class MonitoringIntegrationTest : IntegrationTestBase({
    test("GET /health/ready runs the dependency checks, and is ready once they answer") {
        val client = createManagementClient()

        // Cohort runs the checks in the background, so the first answer may be a 503.
        eventually(10.seconds) {
            val response = client.get("/health/ready")
            response.status shouldBe HttpStatusCode.OK
            assertSoftly(response.bodyAsText()) {
                shouldContain("postgres")
                shouldContain("redis")
                shouldContain("openfga")
                shouldNotContain("thread_deadlocks")
            }
        }
    }

    test("GET /health/live checks only the process") {
        val client = createManagementClient()

        eventually(10.seconds) {
            val response = client.get("/health/live")
            response.status shouldBe HttpStatusCode.OK
            assertSoftly(response.bodyAsText()) {
                shouldContain("thread_deadlocks")
                shouldNotContain("postgres")
            }
        }
    }

    test("GET /health is gone: probes use /health/live and /health/ready") {
        createManagementClient().get("/health").status shouldBe HttpStatusCode.NotFound
    }

    test("GET /metrics returns Prometheus metrics") {
        val client = createManagementClient()
        // Make one API call so the HTTP server metrics exist.
        createAuthenticatedTestClient().get("/api/v1/todo-lists").status shouldBe HttpStatusCode.OK

        // Redis command metrics appear once the connection is used: the health check's PING, soon after start.
        eventually(5.seconds) {
            val response = client.get("/metrics")
            response.status shouldBe HttpStatusCode.OK
            val body = response.bodyAsText()
            assertSoftly(body) {
                shouldContain("jvm_memory")
                shouldContain("lettuce_command_firstresponse_seconds_max")
                shouldContain("r2dbc_pool_connections")
                shouldContain("ktor_http_server_requests")
            }
        }
    }

    test("GET /cohort/logging lists the log levels") {
        val response = createManagementClient().get("/cohort/logging")
        response.status shouldBe HttpStatusCode.OK
        response.bodyAsText() shouldContain "com.example"
    }

    test("the API port serves none of them") {
        val client = createAuthenticatedTestClient()
        for (path in listOf("/health/live", "/health/ready", "/metrics", "/cohort/logging")) {
            client.get(path).status shouldBe HttpStatusCode.NotFound
        }
        client.put("/cohort/logging/com.example/DEBUG").status shouldBe HttpStatusCode.NotFound
    }

    test("the management port serves nothing else") {
        val client = createManagementClient()
        client.get("/api/v1/todo-lists").status shouldBe HttpStatusCode.NotFound
        client.get("/login").status shouldBe HttpStatusCode.NotFound
    }
})
