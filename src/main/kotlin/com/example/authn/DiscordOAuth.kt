package com.example.authn

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.client.request.forms.submitForm
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.auth.OAuthAccessTokenResponse
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

private val REJECTED_TOKEN_STATUSES = setOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)

/** The statuses OAuth gives a token request it refuses (RFC 6749, section 5.2). */
private val REFUSED_TOKEN_STATUSES = setOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized)

class DiscordOAuthProvider(
    private val httpClient: HttpClient,
) {
    suspend fun buildUserSession(principal: OAuthAccessTokenResponse.OAuth2): UserSession {
        val accessToken = principal.accessToken
        @Suppress("TooGenericExceptionCaught")
        val body = try {
            httpClient.get("https://discord.com/api/oauth2/@me") {
                headers[HttpHeaders.Authorization] = "Bearer $accessToken"
                expectSuccess = true
            }.body<DiscordAuthorizationResponse>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw identityLookupFailure(e)
        }
        logger.debug { "OAuth profile received for userId=${body.user.id} username=${body.user.username}" }
        return UserSession(
            userId = body.user.id,
            accessToken = accessToken,
            refreshToken = principal.refreshToken,
            expiration = body.expires,
        )
    }

    suspend fun refreshSession(session: UserSession, clientId: String, clientSecret: String): UserSession {
        val refreshToken = requireNotNull(session.refreshToken) {
            "Session for userId=${session.userId} has no refresh token"
        }
        @Suppress("TooGenericExceptionCaught")
        return try {
            val tokenResponse = httpClient.submitForm(
                url = "https://discord.com/api/oauth2/token",
                formParameters = Parameters.build {
                    append("grant_type", "refresh_token")
                    append("refresh_token", refreshToken)
                    append("client_id", clientId)
                    append("client_secret", clientSecret)
                },
            ) { expectSuccess = true }.body<DiscordTokenResponse>()
            session.copy(
                accessToken = tokenResponse.accessToken,
                refreshToken = tokenResponse.refreshToken,
                expiration = Clock.System.now() + tokenResponse.expiresIn.seconds,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw tokenRefreshFailure(session.userId, e)
        }
    }
}

/**
 * Only a 401 or 403 means Discord rejected the token. Anything else (no answer, another status, a body that couldn't
 * be read) means Discord is unavailable.
 */
private fun identityLookupFailure(e: Exception): RuntimeException =
    if (e is ClientRequestException && e.response.status in REJECTED_TOKEN_STATUSES) {
        OAuthProcessingException("Discord rejected the access token", e)
    } else {
        OAuthProviderUnavailableException("Discord identity lookup failed", e)
    }

/**
 * A 400 or 401 from the token endpoint means Discord refused the refresh (an OAuth error, such as a revoked or expired
 * refresh token). Anything else (no answer, another status such as a 429, a body that couldn't be read) means Discord
 * is unavailable.
 */
private fun tokenRefreshFailure(userId: String, e: Exception): RuntimeException =
    if (e is ClientRequestException && e.response.status in REFUSED_TOKEN_STATUSES) {
        OAuthProcessingException("Discord refused the token refresh for userId=$userId", e)
    } else {
        OAuthProviderUnavailableException("Token refresh failed for userId=$userId", e)
    }

@Serializable
data class DiscordUser(
    val id: String,
    val username: String,
    val discriminator: String,
    val avatar: String?,
)

@Serializable
data class DiscordAuthorizationResponse(
    val scopes: List<String>,
    val expires: Instant,
    val user: DiscordUser,
)

@Serializable
data class DiscordTokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("expires_in")
    val expiresIn: Long,
)
