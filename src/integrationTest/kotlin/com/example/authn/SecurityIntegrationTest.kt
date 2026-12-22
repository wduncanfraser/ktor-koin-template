package com.example.authn

import com.example.IntegrationTestBase
import com.example.core.api.ProblemDetailsDefaults
import com.example.generated.api.models.ProblemDetailsContract
import io.ktor.client.call.body
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.koin.ktor.ext.get
import java.util.UUID

class SecurityIntegrationTest : IntegrationTestBase({
    context("OAuth state") {
        test("/login issues a state and binds it to the browser with a cookie") {
            val client = createTestClient { followRedirects = false }

            val response = client.get("/login")

            response.status shouldBe HttpStatusCode.Found
            val location = Url(response.headers[HttpHeaders.Location]!!)
            location.toString() shouldStartWith "https://discord.com/oauth2/authorize"
            val state = location.parameters["state"]
            state shouldNotBe null
            val cookie = response.setCookie().single { it.name == "oauth_state" }
            cookie.value shouldBe state
            cookie.httpOnly shouldBe true
            cookie.extensions["SameSite"] shouldBe "Lax"
        }

        test("/callback rejects a state with no matching cookie, before any token exchange") {
            val client = createTestClient { followRedirects = false }

            val response = client.get("/callback") {
                parameter("code", "attacker-code")
                parameter("state", "attacker-state")
            }

            response.status shouldBe HttpStatusCode.Unauthorized
            response.shouldBeUnauthorizedProblem()
            response.setCookie().none { it.name == TEST_SESSION_COOKIE_NAME && it.value.isNotEmpty() } shouldBe true
        }

        test("/callback rejects a state that doesn't match this browser's cookie") {
            val client = createTestClient { followRedirects = false }

            val response = client.get("/callback") {
                parameter("code", "attacker-code")
                parameter("state", "attacker-state")
                header(HttpHeaders.Cookie, "oauth_state=victim-state")
            }

            response.status shouldBe HttpStatusCode.Unauthorized
            response.shouldBeUnauthorizedProblem()
            response.setCookie().single { it.name == "oauth_state" }.value shouldBe ""
        }

        test("/callback without a code is a 401 that clears the state, not a new login") {
            listOf(
                "/callback?state=s&error=access_denied",
                "/callback?state=s",
            ).forEach { url ->
                val response = createTestClient { followRedirects = false }.get(url) {
                    header(HttpHeaders.Cookie, "oauth_state=s")
                }

                response.status shouldBe HttpStatusCode.Unauthorized
                response.shouldBeUnauthorizedProblem()
                response.setCookie().single { it.name == "oauth_state" }.value shouldBe ""
            }
        }
    }

    context("unauthenticated API calls") {
        test("get a 401 Problem whatever the path or method") {
            val client = createTestClient { followRedirects = false }
            listOf(
                HttpMethod.Get to "/api/v1/todo-lists",
                HttpMethod.Patch to "/api/v1/todo-lists",
                HttpMethod.Get to "/api/v1/no-such-path",
                HttpMethod.Get to "/sessions",
            ).forEach { (method, path) ->
                val response = client.request(path) { this.method = method }

                response.status shouldBe HttpStatusCode.Unauthorized
                val problem = response.body<ProblemDetailsContract>()
                problem.type shouldBe ProblemDetailsDefaults.Unauthorized.TYPE
                problem.detail shouldBe ProblemDetailsDefaults.AuthenticationRequired.MESSAGE
            }
        }
    }

    context("unmatched API requests") {
        test("a method the path doesn't define is a 405 Problem with an Allow header") {
            val response = createAuthenticatedTestClient().request("/api/v1/todo-lists/${UUID.randomUUID()}") {
                method = HttpMethod.Patch
            }

            response.status shouldBe HttpStatusCode.MethodNotAllowed
            response.headers[HttpHeaders.Allow] shouldBe "GET, PUT, DELETE"
            response.body<ProblemDetailsContract>().type shouldBe ProblemDetailsDefaults.BadRequest.TYPE
        }

        test("an unknown path is a 404 Problem") {
            val response = createAuthenticatedTestClient().get("/api/v1/no-such-path")

            response.status shouldBe HttpStatusCode.NotFound
            response.body<ProblemDetailsContract>().type shouldBe ProblemDetailsDefaults.NotFound.TYPE
        }
    }

    context("session cookie") {
        test("is HttpOnly and SameSite=Lax, as /logout's clearing cookie shows") {
            val client = createAuthenticatedTestClient { followRedirects = false }

            val response = client.get("/logout")

            response.status shouldBe HttpStatusCode.Found
            val cookie = response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }
            cookie.value shouldBe ""
            cookie.httpOnly shouldBe true
            cookie.extensions["SameSite"] shouldBe "Lax"
            // The test app's callback URL isn't https, so the cookie isn't Secure.
            cookie.secure shouldBe false
        }
    }

    context("GET /sessions") {
        test("lists the caller's sessions without OAuth tokens") {
            // Valkey isn't flushed between tests, so use a user no other test signs in as.
            val userId = "sessions-user-${UUID.randomUUID()}"
            val client = createAuthenticatedTestClient(defaultTestSession().copy(userId = userId))

            val response = client.get("/sessions")

            response.status shouldBe HttpStatusCode.OK
            val body = response.bodyAsText()
            body shouldNotContain "accessToken"
            body shouldNotContain "refreshToken"
            body shouldNotContain "test-access-token"
            val sessions = Json.parseToJsonElement(body).jsonArray
            sessions.size shouldBe 1
            sessions.single().jsonObject.keys shouldBe setOf("userId", "expiration")
            body shouldContain userId
        }

        test("is empty, not an error, when the user's session index is gone") {
            val userId = "sessions-user-${UUID.randomUUID()}"
            val client = createAuthenticatedTestClient(defaultTestSession().copy(userId = userId))
            application.get<StatefulRedisConnection<String, String>>().sync()
                .del(RedisSessionStorage.buildUserSessionsKey(userId))

            val response = client.get("/sessions")

            response.status shouldBe HttpStatusCode.OK
            Json.parseToJsonElement(response.bodyAsText()).jsonArray.size shouldBe 0
        }
    }

    context("X-Request-Id") {
        suspend fun echoed(incoming: String): String? =
            createAuthenticatedTestClient().get("/api/v1/todo-lists") {
                header(HttpHeaders.XRequestId, incoming)
            }.headers[HttpHeaders.XRequestId]

        test("keeps 1 to 128 of A-Z a-z 0-9 . _ + / = -") {
            echoed("A.b_c+d/e=-1") shouldBe "A.b_c+d/e=-1"
            echoed("r".repeat(128)) shouldBe "r".repeat(128)
        }

        test("replaces anything else with a generated id") {
            for (incoming in listOf("r".repeat(129), "has space", "semi;colon")) {
                val id = echoed(incoming)
                id shouldNotBe incoming
                id?.length shouldBe 32
            }
        }
    }
})

private suspend fun HttpResponse.shouldBeUnauthorizedProblem() {
    contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
    val problem = body<ProblemDetailsContract>()
    problem.type shouldBe ProblemDetailsDefaults.Unauthorized.TYPE
    problem.status shouldBe HttpStatusCode.Unauthorized.value
    problem.detail shouldBe ProblemDetailsDefaults.Unauthorized.MESSAGE
}
