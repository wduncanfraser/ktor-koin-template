package com.example

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** A sign-in code the stand-in exchanges for a token. */
const val GOOD_AUTH_CODE = "good-code"

/** A sign-in code whose token exchange fails as if Discord were down. */
const val TOKEN_OUTAGE_CODE = "token-outage"

/** A sign-in code whose token exchange Discord rate-limits (a 429). */
const val RATE_LIMITED_CODE = "rate-limited"

/** A sign-in code whose token works but whose identity lookup fails as if Discord were down. */
const val IDENTITY_OUTAGE_CODE = "identity-outage"

/** The only refresh token the stand-in accepts. */
const val GOOD_REFRESH_TOKEN = "good-refresh-token"

/** A refresh token whose refresh finds Discord unavailable (a 503). */
const val OUTAGE_REFRESH_TOKEN = "refresh-outage"

/** A refresh token whose refresh Discord rate-limits (a 429). */
const val RATE_LIMITED_REFRESH_TOKEN = "refresh-rate-limited"

/**
 * A refresh token the stand-in refuses as already used, the way a provider that rotates refresh tokens refuses one
 * another request has just refreshed with.
 */
const val RACED_REFRESH_TOKEN = "raced-refresh-token"

/**
 * Runs during a refresh, before the stand-in answers: what happens while Discord handles it, such as another request
 * storing its refreshed session, or a logout.
 */
@Volatile
var onRefresh: suspend () -> Unit = {}

/** The user the stand-in signs in. */
const val DISCORD_USER_ID = "discord-user"

private val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

/**
 * The shared [HttpClient], answering Discord's token and identity endpoints itself, so sign-in and session refresh
 * run without Discord.
 */
val discordStandInModule = module {
    single<HttpClient> {
        HttpClient(MockEngine { request -> discord(request) }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
    }
}

private suspend fun MockRequestHandleScope.discord(request: HttpRequestData): HttpResponseData {
    val path = request.url.encodedPath
    return when {
        path.endsWith("/oauth2/token") -> {
            val form = parseQueryString(String(request.body.toByteArray()))
            if (form["grant_type"] == "refresh_token") onRefresh()
            token(form)
        }
        path.endsWith("me") -> identity(request.headers[HttpHeaders.Authorization])
        else -> respondError(HttpStatusCode.NotFound)
    }
}

private fun MockRequestHandleScope.token(form: Parameters): HttpResponseData {
    val refresh = form["grant_type"] == "refresh_token"
    val code = form["code"].takeIf { form["grant_type"] == "authorization_code" }
    return when {
        refresh && form["refresh_token"] == GOOD_REFRESH_TOKEN -> tokens("refreshed-access-token")
        refresh && form["refresh_token"] == OUTAGE_REFRESH_TOKEN -> respondError(HttpStatusCode.ServiceUnavailable)
        code == TOKEN_OUTAGE_CODE -> respondError(HttpStatusCode.ServiceUnavailable)
        refresh && form["refresh_token"] == RATE_LIMITED_REFRESH_TOKEN || code == RATE_LIMITED_CODE -> rateLimited()
        code == GOOD_AUTH_CODE || code == IDENTITY_OUTAGE_CODE -> tokens("$code-token")
        else -> respond("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest, JSON_HEADERS)
    }
}

/** Discord's answer when rate-limited: a 429 with a JSON body, not an OAuth error. */
private fun MockRequestHandleScope.rateLimited(): HttpResponseData = respond(
    """{"message":"You are being rate limited.","retry_after":1.5,"global":false}""",
    HttpStatusCode.TooManyRequests,
    JSON_HEADERS,
)

private fun MockRequestHandleScope.tokens(accessToken: String): HttpResponseData = respond(
    """{"access_token":"$accessToken","token_type":"Bearer","refresh_token":"next-refresh-token",""" +
        """"expires_in":${7.days.inWholeSeconds}}""",
    HttpStatusCode.OK,
    JSON_HEADERS,
)

private fun MockRequestHandleScope.identity(authorization: String?): HttpResponseData =
    if (authorization == "Bearer $IDENTITY_OUTAGE_CODE-token") {
        respondError(HttpStatusCode.ServiceUnavailable)
    } else {
        respond(
            """{"scopes":["identify"],"expires":"${Clock.System.now() + 7.days}",""" +
                """"user":{"id":"$DISCORD_USER_ID","username":"$DISCORD_USER_ID","discriminator":"0","avatar":null}}""",
            HttpStatusCode.OK,
            JSON_HEADERS,
        )
    }
