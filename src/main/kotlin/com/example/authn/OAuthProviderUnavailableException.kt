package com.example.authn

/**
 * The OAuth provider couldn't be reached, or answered with a server error or a response that couldn't be read.
 * Unlike [OAuthProcessingException] (the provider rejected the request), it isn't the user's fault: StatusPages
 * answers 502 and logs it as an error.
 */
data class OAuthProviderUnavailableException(
    override val message: String,
    override val cause: Throwable? = null,
) : RuntimeException()
