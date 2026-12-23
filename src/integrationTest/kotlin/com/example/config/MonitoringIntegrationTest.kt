package com.example.config

import com.example.IntegrationTestBase
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlin.time.Duration.Companion.seconds

class MonitoringIntegrationTest : IntegrationTestBase({
    test("GET /health returns registered health checks") {
        val client = createTestClient()

        val response = client.get("/health")
        val body = response.bodyAsText()

        // Cohort health checks run asynchronously, so the endpoint may return
        // 503 if checks haven't completed yet. Either status confirms the
        // endpoint is wired up; validate registered checks appear in the body.
        assertSoftly(body) {
            shouldContain("postgres")
            shouldContain("redis")
            shouldContain("openfga")
            shouldContain("thread_deadlocks")
        }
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
