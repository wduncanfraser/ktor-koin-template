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
 * It's Ktor's `cookie(name, storage)` provider, except for two things. A sign-in gets a new session id
 * ([startSession]). And Ktor's `Max-Age` is fixed, where this cookie expires when its session does: the session's
 * stored record expires then too, and a cookie that outlived it would only get a 401. [configure] sets the cookie's
 * other attributes.
 */
fun SessionsConfig.userSessionCookie(
    name: String,
    storage: SessionStorage,
    signingKey: ByteArray,
    configure: CookieConfiguration.() -> Unit,
) {
    val tracker = UserSessionTracker(storage, defaultSessionSerializer<UserSession>())
    val transport = SessionExpiryCookieTransport(
        name,
        CookieConfiguration().apply(configure),
        listOf(SessionTransportTransformerMessageAuthentication(signingKey)),
    )
    register(SessionProvider(name, UserSession::class, transport, tracker))
}

/** The id of the session this call loaded or stored. */
private val SessionId = AttributeKey<String>("UserSessionId")

/** Marks the call as a sign-in, so [UserSessionTracker] stores its session under a new id. */
private val SignIn = AttributeKey<Unit>("SignIn")

/** A session [saveRefreshedSession] already wrote, which [UserSessionTracker] then doesn't write again. */
private val Saved = AttributeKey<UserSession>("SavedUserSession")

/**
 * Sets [session] as the browser's new session after a sign-in. It always gets a new id: reusing the id of the session
 * the browser already had would let someone who planted their own session cookie in it take over the account that
 * signs in (session fixation).
 */
fun ApplicationCall.startSession(session: UserSession) {
    attributes.put(SignIn, Unit)
    sessions.set(session)
}

/**
 * Saves [session], a refresh of the session this call loaded that used [previousRefreshToken], to [storage] now, and
 * sends its cookie with the response. Ktor would write it only as the response is sent, after the handler ran, where
 * a failed write can't become a Problem. Written here, a Redis failure fails the request before the handler runs.
 *
 * It's saved only if the stored session still has [previousRefreshToken] ([RedisSessionStorage.replaceRefreshed]), so
 * a logout during the refresh holds.
 *
 * Returns true if it saved the session, false if the stored session was deleted or changed in the meantime.
 */
suspend fun ApplicationCall.saveRefreshedSession(
    storage: RedisSessionStorage,
    previousRefreshToken: String,
    session: UserSession,
): Boolean {
    val id = checkNotNull(attributes.getOrNull(SessionId)) { "No session was loaded for this call" }
    val value = defaultSessionSerializer<UserSession>().serialize(session)
    val saved = storage.replaceRefreshed(id, previousRefreshToken, value)
    if (saved) {
        attributes.put(Saved, session)
        sessions.set(session)
    }
    return saved
}

/**
 * The session [storage] holds now under the id of the session this call loaded, or null if it's gone. It differs from
 * the loaded one when another request stored a new version in the meantime, such as a refresh.
 */
suspend fun ApplicationCall.storedSession(storage: SessionStorage): UserSession? {
    val id = checkNotNull(attributes.getOrNull(SessionId)) { "No session was loaded for this call" }
    val stored = try {
        storage.read(id)
    } catch (@Suppress("SwallowedException") _: NoSuchElementException) {
        null
    }
    return stored?.let { defaultSessionSerializer<UserSession>().deserialize(it) }
}

/**
 * Ends this call's session: clears its cookie and deletes it from [storage] now. Ktor would delete it only as the
 * response is sent, where a failure can't become a Problem. Deleted here, a Redis failure is the call's 500, and the
 * cookie is cleared anyway.
 */
suspend fun ApplicationCall.endSession(storage: SessionStorage) {
    // Ktor clears the cookie as the response is sent, a 500 included.
    sessions.clear<UserSession>()
    attributes.takeOrNull(SessionId)?.let { storage.invalidate(it) }
}

/**
 * Uses [session], which another request already stored under this call's session id ([storedSession]), and sends its
 * cookie with the response, without storing it again.
 */
fun ApplicationCall.adoptStoredSession(session: UserSession) {
    attributes.put(Saved, session)
    sessions.set(session)
}

/**
 * Ktor's `SessionTrackerById`, with two changes. A sign-in ([startSession]) gets a new id, where Ktor's would keep the
 * id of the session the call loaded. And it records each stored session's expiry for [SessionExpiryCookieTransport].
 */
private class UserSessionTracker(
    private val storage: SessionStorage,
    private val serializer: SessionSerializer<UserSession>,
) : SessionTracker<UserSession> {
    override suspend fun load(call: ApplicationCall, transport: String?): UserSession? {
        val id = transport ?: return null
        val stored = try {
            storage.read(id)
        } catch (@Suppress("SwallowedException") _: NoSuchElementException) {
            // The session expired or was deleted: the cookie is stale, the same as no cookie.
            null
        }
        return stored?.let { serializer.deserialize(it) }?.also { call.attributes.put(SessionId, id) }
    }

    override suspend fun store(call: ApplicationCall, value: UserSession): String {
        call.attributes.put(SessionExpiration, value.expiration)
        val loaded = call.attributes.getOrNull(SessionId)
        val id = if (loaded != null && SignIn !in call.attributes) {
            loaded
        } else {
            generateSessionId().also { call.attributes.put(SessionId, it) }
        }
        if (call.attributes.getOrNull(Saved) != value) {
            storage.write(id, serializer.serialize(value))
        }
        return id
    }

    override suspend fun clear(call: ApplicationCall) {
        call.attributes.takeOrNull(SessionId)?.let { storage.invalidate(it) }
    }

    override fun validate(value: UserSession) = Unit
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
