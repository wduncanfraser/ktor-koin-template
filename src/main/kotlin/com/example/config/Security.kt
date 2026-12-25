package com.example.config

import com.example.authn.DiscordOAuthProvider
import com.example.authn.OAuthProcessingException
import com.example.authn.adoptStoredSession
import com.example.authn.RedisSessionStorage
import com.example.authn.SessionSummary
import com.example.authn.consumeOAuthStateCookie
import com.example.authn.endSession
import com.example.authn.setOAuthStateCookie
import com.example.authn.saveRefreshedSession
import com.example.authn.storedSession
import com.example.authn.startSession
import com.example.authn.userSessionCookie
import com.example.authn.UserSession
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.authn.OAuthProviderUnavailableException
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration
import io.ktor.client.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.config.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.ktor.ext.inject

private val logger = KotlinLogging.logger {}

fun Application.configureSecurity() {
    val authConfig: AuthenticationConfig = property("authentication")
    this.configureSecurity(authConfig)
}

fun Application.configureSecurity(authConfig: AuthenticationConfig) {
    val httpClient by inject<HttpClient>()
    val redisConnection = inject<StatefulRedisConnection<String, String>>()
    val discordOAuthProvider by inject<DiscordOAuthProvider>()
    val sessionStorage = RedisSessionStorage(redisConnection)
    // Cookies are marked Secure whenever the app is reached over https (inferred from the callback URL).
    val secureCookies = authConfig.oAuth.callbackUrl.startsWith("https://")

    install(Sessions) {
        userSessionCookie(
            name = authConfig.sessionCookieName,
            storage = sessionStorage,
            signingKey = authConfig.sessionSigningKey.hexToByteArray(),
        ) {
            path = "/"
            httpOnly = true
            secure = secureCookies
            extensions["SameSite"] = "Lax"
        }
    }

    install(Authentication) {
        session<UserSession>("auth-session") {
            validate { session ->
                when {
                    session.isExpiredOrExpiringSoon() && session.refreshToken != null ->
                        refresh(session, session.refreshToken, discordOAuthProvider, sessionStorage, authConfig.oAuth)
                    // Nothing to refresh it with: use it until it expires.
                    session.isExpiredOrExpiringSoon(buffer = Duration.ZERO) -> null
                    else -> session
                }
            }
            // A 401 Problem, not a redirect: a frontend's fetch would follow a redirect into the provider's login
            // page. The frontend sends the user to /login itself.
            challenge {
                throw authenticationRequired()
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
            // Ktor's empty 401. Route it through StatusPages instead: a 401 Problem when the request or the
            // provider's answer rejected it, a 502 when the provider couldn't be reached or failed.
            fallback = { cause -> oauthCallbackFailed(cause, secureCookies) }
        }
    }

    routing {
        oauthRoutes(discordOAuthProvider, authConfig.oAuth.postLoginRedirectUrl, secureCookies)

        authenticate("auth-session") {
            get("/sessions") {
                call.sessions.get<UserSession>()?.let { session ->
                    val sessions = sessionStorage.listSessionsByUser(session.userId)
                    // Summaries only: OAuth access/refresh tokens stay server-side.
                    call.respond(sessions.map(SessionSummary::from))
                }
            }
        }

        // A POST, so another site can't sign the user out: SameSite=Lax sends the cookie on a cross-site GET
        // navigation, not on a POST. A frontend calls it with fetch and routes the user itself.
        post("/logout") {
            call.endSession(sessionStorage)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/** `/login` and `/callback`. */
private fun Route.oauthRoutes(
    discordOAuthProvider: DiscordOAuthProvider,
    postLoginRedirectUrl: String,
    secureCookies: Boolean,
) {
    authenticate("auth-oauth-discord") {
        get("/login") {}

        // Only a callback with a code reaches Ktor's OAuth; one without (consent denied, a stale link) would
        // otherwise start a new login. See the plain /callback route below.
        param("code") {
            get("/callback") {
                val principal: OAuthAccessTokenResponse.OAuth2 = call.authentication.principal()
                    ?: throw OAuthProcessingException("Access token is null in OAuth2 payload")
                val session = discordOAuthProvider.buildUserSession(principal)
                call.startSession(session)
                call.respondRedirect(postLoginRedirectUrl)
            }
        }
    }

    get("/callback") {
        call.consumeOAuthStateCookie(null, secureCookies)
        throw OAuthProcessingException("OAuth callback has no code: ${call.request.queryParameters["error"]}")
    }
}

private fun ApplicationCall.oauthCallbackFailed(
    cause: AuthenticationFailedCause.Error,
    secureCookies: Boolean,
): Nothing {
    // An `error` callback never reaches verifyState, which clears the single-use state cookie.
    if (cause is OAuth2RedirectError) consumeOAuthStateCookie(null, secureCookies)
    throw oauthCallbackFailure(cause)
}

/**
 * Refreshes [session] with the provider, using [refreshToken], and stores the result.
 * Returns the session to use, or null for a 401.
 *
 * Once started it finishes even if the call is cancelled (a shutdown timing out): the provider may already have
 * replaced the refresh token, and the stored session must then get the new one.
 */
private suspend fun ApplicationCall.refresh(
    session: UserSession,
    refreshToken: String,
    provider: DiscordOAuthProvider,
    storage: RedisSessionStorage,
    oAuth: OAuthConfig,
): UserSession? = withContext(NonCancellable) {
    try {
        val newSession = provider.refreshSession(
            session,
            oAuth.clientId,
            oAuth.clientSecret,
        )
        if (saveRefreshedSession(storage, refreshToken, newSession)) {
            newSession
        } else {
            // The stored session changed during the refresh: a logout deleted it, so the 401
            // stands, or another request refreshed it first, so use that one.
            sessionRefreshedElsewhere(storage, session) ?: run {
                logger.info { "Session of userId=${session.userId} ended during its refresh" }
                null
            }
        }
    } catch (e: OAuthProviderUnavailableException) {
        // The session hasn't expired, so keep it; a later request refreshes it.
        logger.warn(e) { "Token refresh unavailable for userId=${session.userId}, session kept" }
        session
    } catch (e: OAuthProcessingException) {
        // Another request may have refreshed the session first, and a provider that rotates
        // refresh tokens refuses the used one: then use that request's session. A refusal that
        // comes before it has stored the session is still a 401.
        sessionRefreshedElsewhere(storage, session) ?: run {
            logger.warn(e) {
                "Token refresh refused for userId=${session.userId}, re-authentication required"
            }
            null
        }
    }
}

/**
 * The session another request stored under this call's session id since [loaded] was read, with a new refresh token,
 * which this call then uses; null if it's gone or still has [loaded]'s refresh token.
 */
private suspend fun ApplicationCall.sessionRefreshedElsewhere(
    storage: RedisSessionStorage,
    loaded: UserSession,
): UserSession? = storedSession(storage)
    ?.takeIf { it.refreshToken != loaded.refreshToken }
    ?.also { adoptStoredSession(it) }

private fun authenticationRequired() = ProblemDetailsException(
    type = ProblemDetailsDefaults.Unauthorized.TYPE,
    statusCode = HttpStatusCode.Unauthorized,
    message = ProblemDetailsDefaults.AuthenticationRequired.MESSAGE,
)

/**
 * Ktor reports a failed token request as an [AuthenticationFailedCause.Error] whose message names the exception.
 * An [io.ktor.server.auth.OAuth2Exception] other than a missing access token means the request or the provider's
 * answer rejected it (state mismatch, invalid grant, an OAuth error code); anything else (no answer, a 5xx, an
 * unreadable or incomplete response) means the provider is unavailable.
 */
internal fun oauthCallbackFailure(cause: AuthenticationFailedCause.Error): RuntimeException {
    val rejected = cause is OAuth2InvalidGrantError || cause is OAuth2RedirectError ||
        (OAUTH2_EXCEPTION in cause.message && MISSING_ACCESS_TOKEN !in cause.message)
    return if (rejected) {
        OAuthProcessingException("OAuth callback failed: ${cause.message}")
    } else {
        OAuthProviderUnavailableException("OAuth token request failed: ${cause.message}")
    }
}

private const val OAUTH2_EXCEPTION = "OAuth2Exception"
private const val MISSING_ACCESS_TOKEN = $$"OAuth2Exception$MissingAccessToken"

/**
 * [sessionSigningKey]: the hex-encoded HMAC-SHA256 key that signs session cookies. It has no default, and must be at
 * least [MIN_SIGNING_KEY_BYTES] bytes, the hash's output length (RFC 2104).
 */
@Serializable
data class AuthenticationConfig(
    val sessionCookieName: String,
    val sessionSigningKey: String,
    val oAuth: OAuthConfig,
) {
    init {
        // The message never includes the key.
        require(sessionSigningKey.length >= MIN_SIGNING_KEY_BYTES * 2 && sessionSigningKey.isHex()) {
            "AUTHENTICATION_SESSIONSIGNINGKEY must be at least $MIN_SIGNING_KEY_BYTES bytes of hex " +
                "(${MIN_SIGNING_KEY_BYTES * 2} characters); generate one with openssl rand -hex $MIN_SIGNING_KEY_BYTES"
        }
    }

    companion object {
        const val MIN_SIGNING_KEY_BYTES = 32
    }
}

private fun String.isHex() = length % 2 == 0 && all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }

@Serializable
data class OAuthConfig(
    val callbackUrl: String,
    val clientId: String,
    val clientSecret: String,
    val postLoginRedirectUrl: String,
)
