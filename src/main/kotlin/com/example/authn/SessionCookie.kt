package com.example.authn

import io.ktor.server.application.*
import io.ktor.server.sessions.*
import io.ktor.util.AttributeKey
import kotlin.time.Clock
import kotlin.time.Instant

/** The expiry of the session the tracker stored for this call, read by the transport that sends its cookie. */
private val SessionExpiration = AttributeKey<Instant>("SessionExpiration")

/**
 * Registers the [UserSession] cookie: it carries the session id, signed with [signingKey], and the session itself is
 * kept in [storage].
 *
 * It's Ktor's `cookie(name, storage)` provider, except for the cookie's lifetime. Ktor's `Max-Age` is fixed; this
 * cookie expires when its session does, since the session's stored record expires then too and a cookie that outlived
 * it would only get a 401. [configure] sets the cookie's other attributes.
 */
fun SessionsConfig.userSessionCookie(
    name: String,
    storage: SessionStorage,
    signingKey: ByteArray,
    configure: CookieConfiguration.() -> Unit,
) {
    val tracker = ExpiryRecordingTracker(
        SessionTrackerById(UserSession::class, defaultSessionSerializer<UserSession>(), storage) { _: ApplicationCall ->
            generateSessionId()
        },
    )
    val transport = SessionExpiryCookieTransport(
        name,
        CookieConfiguration().apply(configure),
        listOf(SessionTransportTransformerMessageAuthentication(signingKey)),
    )
    register(SessionProvider(name, UserSession::class, transport, tracker))
}

/** Ktor's tracker, which also records each stored session's expiry for [SessionExpiryCookieTransport]. */
private class ExpiryRecordingTracker(
    private val delegate: SessionTracker<UserSession>,
) : SessionTracker<UserSession> by delegate {
    override suspend fun store(call: ApplicationCall, value: UserSession): String {
        call.attributes.put(SessionExpiration, value.expiration)
        return delegate.store(call, value)
    }
}

/**
 * Ktor's cookie transport, with `Max-Age` set when the cookie is sent: the seconds left until the session the tracker
 * just stored expires.
 */
private class SessionExpiryCookieTransport(
    private val name: String,
    private val configuration: CookieConfiguration,
    private val transformers: List<SessionTransportTransformer>,
) : SessionTransport by SessionTransportCookie(name, configuration, transformers) {
    override fun send(call: ApplicationCall, value: String) {
        val expiration = call.attributes[SessionExpiration]
        val cookie = CookieConfiguration().apply {
            maxAgeInSeconds = (expiration - Clock.System.now()).inWholeSeconds.coerceAtLeast(0)
            encoding = configuration.encoding
            domain = configuration.domain
            path = configuration.path
            secure = configuration.secure
            httpOnly = configuration.httpOnly
            extensions.putAll(configuration.extensions)
        }
        SessionTransportCookie(name, cookie, transformers).send(call, value)
    }
}
