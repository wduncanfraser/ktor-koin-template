package com.example.config

import com.example.IntegrationTestBase.Companion.signedSessionCookie
import com.example.IntegrationTestBase.Companion.testAuthConfig
import com.example.IntegrationTestBase.Companion.TEST_SESSION_COOKIE_NAME
import com.example.integrationTestModule
import com.example.managementClient
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import kotlin.time.Duration.Companion.seconds

/** Port 1 on the loopback: nothing listens, so connections are refused at once. */
private const val NOTHING = "127.0.0.1"
private const val CLOSED_PORT = 1

class DependenciesDownIntegrationTest : FunSpec({
    test("the service starts with Postgres, Redis and OpenFGA down, reports each unready, and stays live") {
        testApplication {
            lateinit var app: Application
            application {
                app = this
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
            startApplication()

            managementClient(app).use { management ->
                eventually(10.seconds) {
                    val response = management.get("/health/ready")
                    response.status shouldBe HttpStatusCode.ServiceUnavailable
                    val body = response.bodyAsText()
                    body shouldContain "Postgres didn't answer"
                    body shouldContain "Redis didn't answer"
                    body shouldContain "OpenFGA didn't answer"
                }
                // Liveness doesn't depend on them, so an outage never gets the service restarted.
                eventually(10.seconds) {
                    management.get("/health/live").status shouldBe HttpStatusCode.OK
                }
            }
            // A session that can't be read because Redis is down is an error, not "signed out".
            val response = client.get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${signedSessionCookie()}")
            }
            response.status shouldBe HttpStatusCode.InternalServerError
            response.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
            // So is a sign-out that can't delete the session: it may still be valid.
            val logout = client.post("/logout") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${signedSessionCookie()}")
            }
            logout.status shouldBe HttpStatusCode.InternalServerError
        }
    }
})
