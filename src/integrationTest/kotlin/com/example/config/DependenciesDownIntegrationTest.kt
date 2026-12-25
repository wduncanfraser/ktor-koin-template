package com.example.config

import com.example.IntegrationTestBase.Companion.testAuthConfig
import com.example.integrationTestModule
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.time.Duration.Companion.seconds

/** Port 1 on the loopback: nothing listens, so connections are refused at once. */
private const val NOTHING = "127.0.0.1"
private const val CLOSED_PORT = 1

class DependenciesDownIntegrationTest : FunSpec({
    test("the service starts with Postgres, Redis and OpenFGA down, reports each unready, and stays live") {
        testApplication {
            application {
                integrationTestModule(
                    databaseConfig = DatabaseConfig(
                        url = "r2dbc:postgresql://$NOTHING:$CLOSED_PORT/todo?connectTimeout=PT1S",
                        user = "todo",
                        password = "todo",
                        poolSize = 1,
                        acquireTimeout = "5s",
                        statementTimeout = "30s",
                    ),
                    redisConfig = RedisConfig(host = NOTHING, port = CLOSED_PORT, password = null),
                    openFgaConfig = OpenFgaConfig(
                        apiUrl = "http://$NOTHING:$CLOSED_PORT",
                        storeName = "todo",
                        storeId = null,
                    ),
                    authConfig = testAuthConfig(),
                    corsConfig = CorsConfig(allowedOrigins = ""),
                )
            }

            eventually(10.seconds) {
                val response = client.get("/health/ready")
                response.status shouldBe HttpStatusCode.ServiceUnavailable
                val body = response.bodyAsText()
                body shouldContain "Postgres didn't answer"
                body shouldContain "Redis didn't answer"
                body shouldContain "OpenFGA didn't answer"
            }
            // Liveness doesn't depend on them, so an outage never gets the service restarted.
            eventually(10.seconds) {
                client.get("/health/live").status shouldBe HttpStatusCode.OK
            }
        }
    }
})
