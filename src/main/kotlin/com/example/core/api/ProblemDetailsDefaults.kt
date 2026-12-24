package com.example.core.api

/**
 * Well-known `type`/message pairs for RFC 9457 problem responses, shared across the places that
 * build them (exception throw sites, StatusPages handlers) so a given problem category always
 * reads the same regardless of which code path produced it.
 *
 * Some categories only define `TYPE`: their message legitimately varies per call site (e.g.
 * [NotFound] embeds the missing id) and hardcoding one here would be wrong, not just
 * redundant. Only add a `MESSAGE` constant when every call site already
 * uses the exact same text.
 */
object ProblemDetailsDefaults {
    object Unauthorized {
        const val TYPE = "https://example.com/errors/unauthorized"
        const val MESSAGE = "Authentication failed, please try again"
    }

    /** A request without a valid session. Uses [Unauthorized]'s type. */
    object AuthenticationRequired {
        const val MESSAGE = "Authentication required"
    }

    /** An identity provider that failed or couldn't be reached during sign-in: not the user's fault. */
    object BadGateway {
        const val TYPE = "https://example.com/errors/bad-gateway"
        const val MESSAGE = "Sign-in provider unavailable, please try again later"
    }

    object NotFound {
        const val TYPE = "https://example.com/errors/not-found"
    }

    object Forbidden {
        const val TYPE = "https://example.com/errors/forbidden"
    }

    object ValidationFailed {
        const val TYPE = "https://example.com/errors/unprocessable-entity"
        const val MESSAGE = "Request validation failed"
    }

    /** An `Idempotency-Key` sent before with a different request; the item names the header. */
    object IdempotencyKeyReused {
        const val TYPE = "https://example.com/errors/idempotency-key-reused"
        const val MESSAGE = "Idempotency key already used for a different request"
    }

    /** A conditional change whose `If-Match` no longer matches the resource's version. */
    object PreconditionFailed {
        const val TYPE = "https://example.com/errors/precondition-failed"
        const val MESSAGE = "Resource has changed since it was read; fetch it again and retry"
    }

    object BadRequest {
        const val TYPE = "https://example.com/errors/bad-request"

        /** A request that doesn't match the API specification; `errors` says what's wrong with each field. */
        const val CONTRACT_VIOLATION = "The request doesn't match the API specification"
    }

    /** A request body over the configured limit. Uses [BadRequest]'s type. */
    object PayloadTooLarge {
        const val MESSAGE = "Request body too large"
    }

    /** A request body whose Content-Type is missing or not one the API accepts. Uses [BadRequest]'s type. */
    object UnsupportedMediaType {
        const val MESSAGE = "Unsupported media type"
    }

    object ServerError {
        const val TYPE = "https://example.com/errors/server-error"
        const val MESSAGE = "Unhandled error, please try again later"
    }
}
