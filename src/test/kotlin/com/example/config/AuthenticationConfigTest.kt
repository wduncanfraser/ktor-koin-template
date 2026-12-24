package com.example.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class AuthenticationConfigTest : FunSpec({
    fun config(key: String) = AuthenticationConfig(
        sessionCookieName = "session",
        sessionSigningKey = key,
        oAuth = OAuthConfig(callbackUrl = "", clientId = "", clientSecret = "", postLoginRedirectUrl = ""),
    )

    test("a key of 32 bytes of hex, in either case, is accepted") {
        config("0123456789abcdef".repeat(4))
        config("0123456789ABCDEF".repeat(4))
    }

    listOf(
        "empty" to "",
        "too short" to "6819b57a326945c1968f45236589",
        "not hex" to "g".repeat(64),
        "an odd length" to "a".repeat(65),
    ).forEach { (name, key) ->
        test("a key that's $name is refused without being echoed") {
            val error = shouldThrow<IllegalArgumentException> { config(key) }
            error.message shouldContain "AUTHENTICATION_SESSIONSIGNINGKEY"
            if (key.isNotEmpty()) error.message.orEmpty() shouldNotContain key
        }
    }
})
