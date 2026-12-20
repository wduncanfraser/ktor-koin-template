package com.example.authn

import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@Serializable
data class UserSession(
    val userId: String,
    val accessToken: String,
    val refreshToken: String?,
    val expiration: Instant,
) {
    // Sized for Discord's 7-day token lifetime; adjust to match your provider's expiry
    fun isExpiredOrExpiringSoon(buffer: Duration = 1.days): Boolean =
        Clock.System.now() >= expiration - buffer
}

/**
 * What `GET /sessions` returns for each of the caller's sessions. Deliberately excludes the OAuth
 * access and refresh tokens, which stay server-side.
 */
@Serializable
data class SessionSummary(
    val userId: String,
    val expiration: Instant,
) {
    companion object {
        fun from(session: UserSession) = SessionSummary(session.userId, session.expiration)
    }
}
