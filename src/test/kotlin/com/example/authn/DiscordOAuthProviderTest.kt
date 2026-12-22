package com.example.authn

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.auth.OAuthAccessTokenResponse
import kotlinx.serialization.json.Json

class DiscordOAuthProviderTest : FunSpec({
    val principal = OAuthAccessTokenResponse.OAuth2(
        accessToken = "access-token",
        tokenType = "Bearer",
        expiresIn = 604_800,
        refreshToken = "refresh-token",
    )

    fun provider(status: HttpStatusCode, body: String) = DiscordOAuthProvider(
        HttpClient(MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        },
    )

    test("builds the session from the identity response") {
        val identity = """
            {"scopes":["identify"],"expires":"2027-01-01T00:00:00Z",
             "user":{"id":"42","username":"user","discriminator":"0","avatar":null}}
        """.trimIndent()

        val session = provider(HttpStatusCode.OK, identity).buildUserSession(principal)

        session.userId shouldBe "42"
        session.accessToken shouldBe "access-token"
        session.refreshToken shouldBe "refresh-token"
    }

    test("a token Discord rejects is an OAuth failure") {
        listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden).forEach { status ->
            shouldThrow<OAuthProcessingException> {
                provider(status, """{"message":"Unauthorized"}""").buildUserSession(principal)
            }
        }
    }

    test("a failed or unreadable identity lookup means Discord is unavailable") {
        listOf(
            HttpStatusCode.InternalServerError to "",
            HttpStatusCode.TooManyRequests to "",
            HttpStatusCode.OK to """{"unexpected":true}""",
        ).forEach { (status, body) ->
            shouldThrow<OAuthProviderUnavailableException> {
                provider(status, body).buildUserSession(principal)
            }
        }
    }
})
