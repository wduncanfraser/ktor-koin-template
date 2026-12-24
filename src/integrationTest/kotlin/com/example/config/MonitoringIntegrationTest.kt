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
        val client = createTestClient()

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
        val client = createTestClient()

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
        createTestClient().get("/health").status shouldBe HttpStatusCode.NotFound
    }

    test("GET /metrics returns Prometheus metrics") {
        val client = createTestClient()

        // Redis command metrics appear once the connection is used: the health check's PING, soon after start.
        eventually(5.seconds) {
            val response = client.get("/metrics")
            response.status shouldBe HttpStatusCode.OK
            val body = response.bodyAsText()
            assertSoftly(body) {
                shouldContain("jvm_memory")
                shouldContain("lettuce_command_firstresponse_seconds_max")
                shouldContain("r2dbc_pool_connections")
            }
        }
    }
})
