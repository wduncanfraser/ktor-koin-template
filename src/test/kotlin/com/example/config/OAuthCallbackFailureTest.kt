package com.example.config

import com.example.authn.OAuthProcessingException
import com.example.authn.OAuthProviderUnavailableException
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.OAuth2Exception
import io.ktor.server.auth.OAuth2InvalidGrantError
import java.io.IOException

class OAuthCallbackFailureTest : FunSpec({
    // Ktor's message for a failed token request, which names the exception.
    fun tokenRequestFailed(cause: Throwable) =
        AuthenticationFailedCause.Error("Failed to request OAuth2 access token due to $cause")

    test("a state mismatch, invalid grant or OAuth error is a rejection") {
        listOf(
            tokenRequestFailed(OAuth2Exception.InvalidNonce()),
            OAuth2InvalidGrantError(OAuth2Exception.InvalidGrant("bad code")),
            tokenRequestFailed(OAuth2Exception.UnknownException("bad client", "invalid_client")),
        ).forEach { cause ->
            oauthCallbackFailure(cause).shouldBeInstanceOf<OAuthProcessingException>()
        }
    }

    test("no answer, a server error or an incomplete answer means the provider is unavailable") {
        listOf(
            tokenRequestFailed(IOException("Connection refused")),
            tokenRequestFailed(IOException("Access token query failed with http status 503 Service Unavailable")),
            tokenRequestFailed(OAuth2Exception.MissingAccessToken()),
        ).forEach { cause ->
            oauthCallbackFailure(cause).shouldBeInstanceOf<OAuthProviderUnavailableException>()
        }
    }
})
