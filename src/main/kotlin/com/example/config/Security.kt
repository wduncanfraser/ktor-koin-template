package com.example.config

import com.example.authn.DiscordOAuthProvider
import com.example.authn.OAuthProcessingException
import com.example.authn.RedisSessionStorage
import com.example.authn.SessionSummary
import com.example.authn.consumeOAuthStateCookie
import com.example.authn.setOAuthStateCookie
import com.example.authn.UserSession
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.config.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.koin.ktor.ext.inject
import kotlin.time.Duration.Companion.days

private val logger = KotlinLogging.logger {}

private val SESSION_COOKIE_MAX_AGE = 7.days

fun Application.configureSecurity() {
    val authConfig: AuthenticationConfig = property("authentication")
    this.configureSecurity(authConfig)
}

fun Application.configureSecurity(authConfig: AuthenticationConfig) {
    val httpClient by inject<HttpClient>()
    val redisConnection by inject<StatefulRedisConnection<String, String>>()
    val discordOAuthProvider by inject<DiscordOAuthProvider>()
    val sessionStorage = RedisSessionStorage(redisConnection)
    // Cookies are marked Secure whenever the app is reached over https (inferred from the callback URL).
    val secureCookies = authConfig.oAuth.callbackUrl.startsWith("https://")

    install(Sessions) {
        val secretSignKey = authConfig.sessionSigningKey.hexToByteArray()
        cookie<UserSession>(
            name = authConfig.sessionCookieName,
            storage = sessionStorage,
        ) {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = secureCookies
            cookie.extensions["SameSite"] = "Lax"
            // Ktor's cookie lifetime is fixed, not per session: sized for Discord's 7-day tokens, and renewed
            // whenever a refresh re-sends the cookie. Adjust it to your provider's token lifetime.
            cookie.maxAgeInSeconds = SESSION_COOKIE_MAX_AGE.inWholeSeconds
            transform(SessionTransportTransformerMessageAuthentication(secretSignKey))
        }
    }

    install(Authentication) {
        session<UserSession>("auth-session") {
            validate { session ->
                when {
                    session.isExpiredOrExpiringSoon() && session.refreshToken != null -> {
                        @Suppress("TooGenericExceptionCaught")
                        try {
                            val newSession = discordOAuthProvider.refreshSession(
                                session,
                                authConfig.oAuth.clientId,
                                authConfig.oAuth.clientSecret,
                            )
                            sessions.set(newSession)
                            newSession
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.warn(e) {
                                "Token refresh failed for userId=${session.userId}, re-authentication required"
                            }
                            null
                        }
                    }
                    session.isExpiredOrExpiringSoon() -> null
                    else -> session
                }
            }
            challenge {
                call.respondRedirect("/login")
            }
        }

        oauth("auth-oauth-discord") {
            urlProvider = { authConfig.oAuth.callbackUrl }
            providerLookup = {
                OAuthServerSettings.OAuth2ServerSettings(
                    name = "discord",
                    authorizeUrl = "https://discord.com/oauth2/authorize",
                    accessTokenUrl = "https://discord.com/api/oauth2/token",
                    requestMethod = HttpMethod.Post,
                    clientId = authConfig.oAuth.clientId,
                    clientSecret = authConfig.oAuth.clientSecret,
                    defaultScopes = listOf("identify"),
                    onStateCreated = { call, state -> call.setOAuthStateCookie(state, secureCookies) },
                    verifyState = { call, state -> call.consumeOAuthStateCookie(state, secureCookies) },
                )
            }
            client = httpClient
            // A failed callback (state missing or mismatched, failed token exchange) would otherwise get
            // Ktor's empty 401. Route it through StatusPages' OAuthProcessingException handler instead, which
            // logs it and responds with an RFC 9457 401.
            fallback = { cause -> oauthCallbackFailed(cause) }
        }
    }

    routing {
        authenticate("auth-oauth-discord") {
            get("/login") {}

            get("/callback") {
                val principal: OAuthAccessTokenResponse.OAuth2 = call.authentication.principal()
                    ?: throw OAuthProcessingException("Access token is null in OAuth2 payload")
                val session = discordOAuthProvider.buildUserSession(principal)
                call.sessions.set(session)
                call.respondRedirect(authConfig.oAuth.postLoginRedirectUrl)
            }
        }

        authenticate("auth-session") {
            get("/sessions") {
                call.sessions.get<UserSession>()?.let { session ->
                    val sessions = sessionStorage.listSessionsByUser(session.userId)
                    // Summaries only: OAuth access/refresh tokens stay server-side.
                    call.respond(sessions.map(SessionSummary::from))
                }
            }
        }

        get("/logout") {
            call.sessions.clear<UserSession>()
            call.respondRedirect("/login")
        }
    }
}

private fun oauthCallbackFailed(cause: AuthenticationFailedCause.Error): Nothing =
    throw OAuthProcessingException("OAuth callback failed: ${cause.message}")

@Serializable
data class AuthenticationConfig(
    val sessionCookieName: String,
    val sessionSigningKey: String,
    val oAuth: OAuthConfig,
)

@Serializable
data class OAuthConfig(
    val callbackUrl: String,
    val clientId: String,
    val clientSecret: String,
    val postLoginRedirectUrl: String,
)
