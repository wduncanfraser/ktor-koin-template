package com.example.authn

import com.example.DISCORD_USER_ID
import com.example.GOOD_AUTH_CODE
import com.example.GOOD_REFRESH_TOKEN
import com.example.IDENTITY_OUTAGE_CODE
import com.example.IntegrationTestBase
import com.example.OUTAGE_REFRESH_TOKEN
import com.example.RACED_REFRESH_TOKEN
import com.example.RATE_LIMITED_CODE
import com.example.RATE_LIMITED_REFRESH_TOKEN
import com.example.onRefresh
import com.example.TOKEN_OUTAGE_CODE
import com.example.core.api.ProblemDetailsDefaults
import com.example.generated.api.models.ProblemDetailsContract
import io.ktor.client.call.body
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.output.StatusOutput
import io.lettuce.core.protocol.CommandArgs
import io.lettuce.core.protocol.CommandType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.koin.ktor.ext.get
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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

        test("a known path with a trailing slash is a 404 Problem, not a 405") {
            val client = createAuthenticatedTestClient()
            val responses = listOf(
                client.get("/api/v1/todo-lists/"),
                client.delete("/api/v1/todo-lists/${UUID.randomUUID()}/"),
            )

            responses.forEach { response ->
                response.status shouldBe HttpStatusCode.NotFound
                response.headers[HttpHeaders.Allow] shouldBe null
                response.body<ProblemDetailsContract>().type shouldBe ProblemDetailsDefaults.NotFound.TYPE
            }
        }

        test("an unknown path is a 404 Problem") {
            val response = createAuthenticatedTestClient().get("/api/v1/no-such-path")

            response.status shouldBe HttpStatusCode.NotFound
            response.body<ProblemDetailsContract>().type shouldBe ProblemDetailsDefaults.NotFound.TYPE
        }
    }

    context("session cookie") {
        test("is HttpOnly and SameSite=Lax, as /logout's clearing cookie shows") {
            val client = createAuthenticatedTestClient()

            val response = client.post("/logout")

            response.status shouldBe HttpStatusCode.NoContent
            val cookie = response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }
            cookie.value shouldBe ""
            cookie.httpOnly shouldBe true
            cookie.extensions["SameSite"] shouldBe "Lax"
            // The test app's callback URL isn't https, so the cookie isn't Secure.
            cookie.secure shouldBe false
        }
    }

    context("sign-in") {
        suspend fun callback(code: String): HttpResponse =
            createTestClient { followRedirects = false }.get("/callback") {
                parameter("state", "s")
                parameter("code", code)
                header(HttpHeaders.Cookie, "oauth_state=s")
            }

        test("a good code signs the user in and clears the state") {
            val response = callback(GOOD_AUTH_CODE)

            response.status shouldBe HttpStatusCode.Found
            response.setCookie().single { it.name == "oauth_state" }.value shouldBe ""
            val sessionCookie = response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }
            // The cookie lasts as long as the session: Discord's token lifetime.
            sessionCookie.maxAge shouldBeExpiryIn 7.days
            val session = sessionCookie.value
            val sessions = createTestClient().get("/sessions") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$session")
            }
            sessions.status shouldBe HttpStatusCode.OK
            sessions.bodyAsText() shouldContain DISCORD_USER_ID
        }

        test("gets a new session id, not the one the browser already had") {
            // Someone else's valid session, planted in the browser before the user signs in.
            val planted = writeSignedSessionCookie(application.get(), secondTestSession())

            val response = createTestClient { followRedirects = false }.get("/callback") {
                parameter("state", "s")
                parameter("code", GOOD_AUTH_CODE)
                header(HttpHeaders.Cookie, "oauth_state=s; $TEST_SESSION_COOKIE_NAME=$planted")
            }

            response.status shouldBe HttpStatusCode.Found
            val issued = response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }.value
            issued shouldNotBe planted
            val plantedSessions = createTestClient().get("/sessions") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$planted")
            }
            plantedSessions.bodyAsText() shouldNotContain DISCORD_USER_ID
        }

        test("a code Discord refuses is a 401 Problem") {
            val response = callback("refused-code")

            response.status shouldBe HttpStatusCode.Unauthorized
            response.shouldBeUnauthorizedProblem()
            response.setCookie().single { it.name == "oauth_state" }.value shouldBe ""
        }

        test("Discord failing to answer, or rate-limiting, is a 502 Problem") {
            for (code in listOf(TOKEN_OUTAGE_CODE, RATE_LIMITED_CODE, IDENTITY_OUTAGE_CODE)) {
                val response = callback(code)

                response.status shouldBe HttpStatusCode.BadGateway
                response.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
            }
        }
    }

    context("session") {
        suspend fun cookieFor(refreshToken: String?, expiresIn: kotlin.time.Duration): String =
            writeSignedSessionCookie(
                application.get(),
                defaultTestSession().copy(refreshToken = refreshToken, expiration = Clock.System.now() + expiresIn),
            )

        test("a forged cookie is a 401") {
            val response = createTestClient().get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${UUID.randomUUID()}/forged")
            }

            response.status shouldBe HttpStatusCode.Unauthorized
        }

        test("one near expiry is refreshed and its cookie re-issued") {
            val cookie = cookieFor(GOOD_REFRESH_TOKEN, 2.hours)

            val response = createTestClient().get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
            }

            response.status shouldBe HttpStatusCode.OK
            val reissued = response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }
            reissued.value shouldBe cookie
            // Re-issued to last as long as the refreshed session, not the 2 hours the old one had left.
            reissued.maxAge shouldBeExpiryIn 7.days
        }

        test("one near expiry is kept when Discord can't be reached, or rate-limits, to refresh it") {
            for (refreshToken in listOf(OUTAGE_REFRESH_TOKEN, RATE_LIMITED_REFRESH_TOKEN)) {
                val cookie = cookieFor(refreshToken, 2.hours)

                val response = createTestClient().get("/api/v1/todo-lists") {
                    header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
                }

                response.status shouldBe HttpStatusCode.OK
                response.setCookie().none { it.name == TEST_SESSION_COOKIE_NAME } shouldBe true
            }
        }

        test("one far from expiry keeps its cookie") {
            val response = createAuthenticatedTestClient().get("/api/v1/todo-lists")

            response.status shouldBe HttpStatusCode.OK
            response.setCookie().none { it.name == TEST_SESSION_COOKIE_NAME } shouldBe true
        }

        test("a refresh refused because another request refreshed first uses that request's session") {
            val storage = RedisSessionStorage(lazyOf(application.get<StatefulRedisConnection<String, String>>()))
            val sessionId = UUID.randomUUID().toString()
            val raced = defaultTestSession().copy(
                refreshToken = RACED_REFRESH_TOKEN,
                expiration = Clock.System.now() + 2.hours,
            )
            val rotated = raced.copy(
                accessToken = "rotated-access-token",
                refreshToken = "rotated-refresh-token",
                expiration = Clock.System.now() + 7.days,
            )
            storage.write(sessionId, Json.encodeToString(raced))
            onRefresh = { storage.write(sessionId, Json.encodeToString(rotated)) }

            val response = try {
                createTestClient().get("/api/v1/todo-lists") {
                    header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${signedSessionCookie(sessionId)}")
                }
            } finally {
                onRefresh = {}
            }

            response.status shouldBe HttpStatusCode.OK
            response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }.maxAge shouldBeExpiryIn 7.days
            Json.decodeFromString<UserSession>(storage.read(sessionId)) shouldBe rotated
        }

        test("a refresh that finishes after another request stored its own uses that request's session") {
            val storage = RedisSessionStorage(lazyOf(application.get<StatefulRedisConnection<String, String>>()))
            val sessionId = UUID.randomUUID().toString()
            val session = defaultTestSession().copy(
                refreshToken = GOOD_REFRESH_TOKEN,
                expiration = Clock.System.now() + 2.hours,
            )
            val other = session.copy(
                accessToken = "other-access-token",
                refreshToken = "other-refresh-token",
                expiration = Clock.System.now() + 7.days,
            )
            storage.write(sessionId, Json.encodeToString(session))
            onRefresh = { storage.write(sessionId, Json.encodeToString(other)) }

            val response = try {
                createTestClient().get("/api/v1/todo-lists") {
                    header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${signedSessionCookie(sessionId)}")
                }
            } finally {
                onRefresh = {}
            }

            response.status shouldBe HttpStatusCode.OK
            Json.decodeFromString<UserSession>(storage.read(sessionId)) shouldBe other
        }

        test("a refresh that has started finishes even if the request is cancelled") {
            val storage = RedisSessionStorage(lazyOf(application.get<StatefulRedisConnection<String, String>>()))
            val sessionId = UUID.randomUUID().toString()
            val session = defaultTestSession().copy(
                refreshToken = GOOD_REFRESH_TOKEN,
                expiration = Clock.System.now() + 2.hours,
            )
            storage.write(sessionId, Json.encodeToString(session))
            suspend fun storedRefreshToken() = Json.decodeFromString<UserSession>(storage.read(sessionId)).refreshToken
            val started = CompletableDeferred<Unit>()
            val discordAnswers = CompletableDeferred<Unit>()
            onRefresh = {
                started.complete(Unit)
                discordAnswers.await()
            }

            try {
                val request = async {
                    createTestClient().get("/api/v1/todo-lists") {
                        header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${signedSessionCookie(sessionId)}")
                    }
                }
                started.await()
                request.cancelAndJoin()
                discordAnswers.complete(Unit)

                // Discord has replaced the refresh token, so the stored session must get the new one.
                withTimeout(5.seconds) {
                    while (storedRefreshToken() == GOOD_REFRESH_TOKEN) {
                        delay(50.milliseconds)
                    }
                }
            } finally {
                onRefresh = {}
            }
            storedRefreshToken() shouldBe "next-refresh-token"
        }

        test("a logout while the session is being refreshed holds: the refresh doesn't bring it back") {
            val storage = RedisSessionStorage(lazyOf(application.get<StatefulRedisConnection<String, String>>()))
            val sessionId = UUID.randomUUID().toString()
            val session = defaultTestSession().copy(
                refreshToken = GOOD_REFRESH_TOKEN,
                expiration = Clock.System.now() + 2.hours,
            )
            storage.write(sessionId, Json.encodeToString(session))
            onRefresh = { storage.invalidate(sessionId) }

            val response = try {
                createTestClient().get("/api/v1/todo-lists") {
                    header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=${signedSessionCookie(sessionId)}")
                }
            } finally {
                onRefresh = {}
            }

            response.status shouldBe HttpStatusCode.Unauthorized
            response.setCookie().none { it.name == TEST_SESSION_COOKIE_NAME && it.value.isNotEmpty() } shouldBe true
            shouldThrow<NoSuchElementException> { storage.read(sessionId) }
        }

        test("a refused refresh requires signing in again") {
            val cookie = cookieFor("revoked", 2.hours)

            val response = createTestClient().get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
            }

            response.status shouldBe HttpStatusCode.Unauthorized
        }

        test("a session without a refresh token is used until it expires") {
            val cookie = cookieFor(null, 2.hours)

            val response = createTestClient().get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
            }

            response.status shouldBe HttpStatusCode.OK
        }

        test("POST /logout ends it") {
            val cookie = cookieFor(null, 7.days)
            val client = createTestClient { followRedirects = false }

            val response = client.post("/logout") { header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie") }

            response.status shouldBe HttpStatusCode.NoContent
            response.headers[HttpHeaders.Location] shouldBe null
            response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }.value shouldBe ""
            client.get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
            }.status shouldBe HttpStatusCode.Unauthorized
        }

        test("POST /logout that can't delete the session is a 500, and clears the cookie") {
            val cookie = cookieFor(null, 7.days)
            val config = redisConfig()
            val redisClient = RedisClient.create(RedisURI.create(config.host, config.port))
            // Its own connection: the app's queues commands behind the paused delete.
            val response = redisClient.connect().use { connection ->
                fun client(vararg args: Any) = connection.sync().dispatch(
                    CommandType.CLIENT,
                    StatusOutput(StringCodec.UTF8),
                    CommandArgs(StringCodec.UTF8).apply { args.forEach { add(it.toString()) } },
                )
                // Writes wait, past the app's command timeout; the session can still be read.
                client("PAUSE", 5_000, "WRITE")
                try {
                    createTestClient().post("/logout") {
                        header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
                    }
                } finally {
                    client("UNPAUSE")
                }
            }
            redisClient.shutdown()

            response.status shouldBe HttpStatusCode.InternalServerError
            response.setCookie().single { it.name == TEST_SESSION_COOKIE_NAME }.value shouldBe ""
        }

        test("POST /logout without a session succeeds") {
            createTestClient().post("/logout").status shouldBe HttpStatusCode.NoContent
        }

        test("GET /logout doesn't end it, so another site can't sign the user out") {
            val cookie = cookieFor(null, 7.days)
            val client = createTestClient { followRedirects = false }

            val response = client.get("/logout") { header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie") }

            response.status shouldBe HttpStatusCode.MethodNotAllowed
            client.get("/api/v1/todo-lists") {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$cookie")
            }.status shouldBe HttpStatusCode.OK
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

        test("the user's session index expires with their last session, and drops expired ones") {
            val connection = application.get<StatefulRedisConnection<String, String>>()
            val storage = RedisSessionStorage(lazyOf(connection))
            val redis = connection.sync()
            val userId = "sessions-user-${UUID.randomUUID()}"
            val key = RedisSessionStorage.buildUserSessionsKey(userId)
            val now = Clock.System.now()
            suspend fun write(id: String, expiresIn: kotlin.time.Duration) = storage.write(
                id,
                Json.encodeToString(defaultTestSession().copy(userId = userId, expiration = now + expiresIn)),
            )
            redis.zadd(key, (now - 1.hours).toEpochMilliseconds().toDouble(), "expired")

            write("first", 2.days)
            redis.pexpiretime(key) shouldBe (now + 2.days).toEpochMilliseconds()
            redis.zscore(key, "expired") shouldBe null

            write("second", 7.days)
            redis.pexpiretime(key) shouldBe (now + 7.days).toEpochMilliseconds()

            write("third", 1.days)
            redis.pexpiretime(key) shouldBe (now + 7.days).toEpochMilliseconds()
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

/** A cookie's `Max-Age` is [expiresIn], give or take the few seconds the test took. */
private infix fun Int?.shouldBeExpiryIn(expiresIn: kotlin.time.Duration) {
    val maxAge = this.shouldNotBeNull()
    maxAge.toLong() shouldBeInRange (expiresIn.inWholeSeconds - 60)..expiresIn.inWholeSeconds
}
