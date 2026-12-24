package com.example.core.api.extensions

import com.example.config.ApiJson
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.core.api.headerError
import com.example.core.idempotency.Idempotent
import com.example.core.idempotency.IdempotencyKey
import com.example.core.idempotency.IdempotentRequest
import com.example.core.idempotency.StoredResponse
import com.example.core.validation.ErrorCode
import com.example.generated.api.controllers.TypedApplicationCall
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respondText
import kotlinx.serialization.serializer

/**
 * The idempotent request for a create that sent [key] as its `Idempotency-Key`. The fingerprint is this call's
 * method, path and body; the stored response is a 201 of [toContract] of what's created.
 */
suspend inline fun <T, reified C : Any> TypedApplicationCall<C>.idempotentCreate(
    userId: String,
    key: String,
    crossinline toContract: (T) -> C,
): IdempotentRequest<T> {
    val fingerprint = IdempotencyKey.fingerprint(request.httpMethod.value, request.path(), receive<ByteArray>())
    return IdempotentRequest(IdempotencyKey(userId, key, fingerprint), HttpStatusCode.Created.value) { value: T ->
        ApiJson.encodeToString(serializer<C>(), toContract(value))
    }
}

/**
 * Responds to a create: a 201 of [toContract] of what was created, or, for a request with an idempotency key, the
 * response stored for it, so the first response and every replay are the same bytes. The `ETag` is that of the
 * body's [version].
 */
suspend inline fun <T, reified C : Any> TypedApplicationCall<C>.respondCreated(
    outcome: Idempotent<T>,
    toContract: (T) -> C,
    version: (C) -> Long,
) = when (outcome) {
    is Idempotent.Replayed -> respondStored(outcome.response, version)
    is Idempotent.Created -> outcome.response?.let { respondStored(it, version) } ?: run {
        val contract = toContract(outcome.value)
        setETag(version(contract))
        respondTyped(HttpStatusCode.Created, contract)
    }
}

/**
 * Sends a stored create response with the `ETag` of its body's [version]. A replayed tag may be stale by now; a
 * change that sends it gets a 412. A body without a version, stored before resources had one, gets no `ETag`.
 */
suspend inline fun <reified C : Any> ApplicationCall.respondStored(response: StoredResponse, version: (C) -> Long) {
    runCatching { ApiJson.decodeFromString(serializer<C>(), response.body) }.getOrNull()
        ?.let { setETag(version(it)) }
    respondStored(response)
}

/** The 422 for an `Idempotency-Key` used before with a different request. */
fun idempotencyKeyReused() = ProblemDetailsException(
    type = ProblemDetailsDefaults.IdempotencyKeyReused.TYPE,
    statusCode = HttpStatusCode.UnprocessableEntity,
    message = ProblemDetailsDefaults.IdempotencyKeyReused.MESSAGE,
    errors = listOf(headerError(IDEMPOTENCY_KEY_HEADER, ErrorCode.IDEMPOTENCY_KEY_REUSED)),
)

/** The header a client sends to make a create idempotent. */
const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"

/** Sends a [StoredResponse]: its status, and its body as JSON. */
suspend fun ApplicationCall.respondStored(response: StoredResponse) =
    respondText(response.body, ContentType.Application.Json, HttpStatusCode.fromValue(response.status))
