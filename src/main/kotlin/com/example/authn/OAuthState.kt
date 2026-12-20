package com.example.authn

import io.ktor.http.Cookie
import io.ktor.server.application.ApplicationCall
import kotlin.time.Duration.Companion.minutes

private const val OAUTH_STATE_COOKIE = "oauth_state"
private val OAUTH_STATE_TTL = 10.minutes

/**
 * Binds the OAuth `state` to the browser that started the login, so `/callback` only accepts a
 * state this browser was issued. Without it, an attacker can complete a login with *their* code in
 * a victim's browser (login CSRF). Ktor's default [io.ktor.server.auth.GenerateOnlyNonceManager]
 * generates a state but never verifies it.
 *
 * SameSite=Lax (not Strict) so the cookie is sent on the top-level redirect back from the provider.
 */
fun ApplicationCall.setOAuthStateCookie(state: String, secure: Boolean) {
    response.cookies.append(stateCookie(state, OAUTH_STATE_TTL.inWholeSeconds.toInt(), secure))
}

/**
 * Verifies the callback's [state] against the cookie set by [setOAuthStateCookie], then clears the
 * cookie so a state can't be replayed. Runs before the token exchange; a mismatch fails
 * authentication with 401.
 *
 * Returns whether the state matched.
 */
fun ApplicationCall.consumeOAuthStateCookie(state: String?, secure: Boolean): Boolean {
    val expected = request.cookies[OAUTH_STATE_COOKIE]
    response.cookies.append(stateCookie("", 0, secure))
    return !state.isNullOrEmpty() && state == expected
}

private fun stateCookie(value: String, maxAge: Int, secure: Boolean) = Cookie(
    name = OAUTH_STATE_COOKIE,
    value = value,
    maxAge = maxAge,
    path = "/",
    secure = secure,
    httpOnly = true,
    extensions = mapOf("SameSite" to "Lax"),
)
