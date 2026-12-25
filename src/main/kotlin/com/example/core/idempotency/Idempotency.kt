package com.example.core.idempotency

import com.example.core.repository.RepositoryError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.andThen
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import org.jooq.DSLContext
import java.security.MessageDigest
import kotlin.time.Duration

/**
 * An `Idempotency-Key` a user sent, with the [fingerprint] of the request that carried it. Keys are scoped to their
 * user, so two users' identical keys are different keys.
 */
data class IdempotencyKey(val userId: String, val key: String, val fingerprint: String) {
    companion object {
        /**
         * The hex SHA-256 of `METHOD path\nbody`: the request path without its query string, in lower case (an id may
         * be spelled in either), and the body's bytes as sent. A retry must match it byte for byte, so the same body
         * re-encoded (other whitespace, other member order) is a different request.
         */
        fun fingerprint(method: String, path: String, body: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("$method ${path.lowercase()}\n".toByteArray())
            digest.update(body)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** The response a retry replays: the first request's status and body, byte for byte. */
data class StoredResponse(val status: Int, val body: String)

/** A key as a retry finds it: the first request's fingerprint, and the response to replay. */
data class StoredKey(val fingerprint: String, val response: StoredResponse?)

/**
 * What makes a create idempotent: the [key], and the response to store for it. [encode] renders the created value as
 * the response body; it comes from the controller, so services never see API types.
 */
class IdempotentRequest<in T>(val key: IdempotencyKey, val status: Int, val encode: (T) -> String)

/** The outcome of an idempotent create. */
sealed interface Idempotent<out T> {
    /** The create ran. [response] is what was stored for the key, or null if the request had none. */
    data class Created<T>(val value: T, val response: StoredResponse?) : Idempotent<T>

    /** The key was used before with the same request: nothing was created, and this is the first response. */
    data class Replayed(val response: StoredResponse) : Idempotent<Nothing>
}

/** Why an idempotent create couldn't run. Services map it to their own error. */
sealed interface IdempotencyError {
    /** The key was used before with a different request (another body, or another endpoint). */
    data object KeyReused : IdempotencyError

    /** The key couldn't be claimed or stored. The caller can only treat it as unexpected; [cause] is for logging. */
    data class Unexpected(val cause: Throwable?) : IdempotencyError
}

private fun RepositoryError.unexpected() = IdempotencyError.Unexpected(cause)

/**
 * Makes creates idempotent. A service calls [run] inside the create's transaction, so the key's row commits or rolls
 * back with what was created. A failed create stores nothing, and its key can be retried.
 */
class Idempotency(private val repository: IdempotencyRepository, private val ttl: Duration) {
    /**
     * Runs [create] in [ctx], the caller's transaction, unless [request]'s key was used before. With no [request] it
     * just runs [create].
     *
     * A concurrent request with the same key waits for this transaction, then replays its response.
     *
     * Returns [Idempotent.Created], or [Idempotent.Replayed] for a key used before with the same request, or the error
     * [mapError] makes of [IdempotencyError.KeyReused] for one used with a different request.
     */
    suspend fun <T, E> run(
        ctx: DSLContext,
        request: IdempotentRequest<T>?,
        mapError: (IdempotencyError) -> E,
        create: suspend () -> Result<T, E>,
    ): Result<Idempotent<T>, E> = if (request == null) {
        create().map { Idempotent.Created(it, null) }
    } else {
        coroutineBinding {
            val replay = claim(ctx, request.key).mapError(mapError).bind()
            if (replay != null) {
                Idempotent.Replayed(replay)
            } else {
                val value = create().bind()
                val response = StoredResponse(request.status, request.encode(value))
                repository.complete(ctx, request.key, response)
                    .mapError { mapError(it.unexpected()) }
                    .bind()
                Idempotent.Created(value, response)
            }
        }
    }

    /** Claims [key], returning null if this request owns it now, or the response to replay if it was used before. */
    private suspend fun claim(ctx: DSLContext, key: IdempotencyKey): Result<StoredResponse?, IdempotencyError> =
        repository.claim(ctx, key, ttl)
            .mapError { it.unexpected() }
            .andThen { owned -> if (owned) Ok(null) else replay(ctx, key) }

    private suspend fun replay(ctx: DSLContext, key: IdempotencyKey): Result<StoredResponse, IdempotencyError> =
        repository.get(ctx, key)
            .mapError { it.unexpected() }
            .andThen { stored ->
                when {
                    stored.fingerprint != key.fingerprint -> Err(IdempotencyError.KeyReused)
                    // A committed row always has its response; one without is a row no create finished.
                    stored.response == null ->
                        Err(IdempotencyError.Unexpected(IllegalStateException("idempotency key has no response")))
                    else -> Ok(stored.response)
                }
            }
}
