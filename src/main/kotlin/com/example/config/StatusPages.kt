package com.example.config

import com.example.authn.OAuthProcessingException
import com.example.authn.OAuthProviderUnavailableException
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.generated.api.models.ProblemDetailsContract
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json

private val logger = KotlinLogging.logger {}

private fun ApplicationCall.problemInstance(): String =
    callId?.let { "urn:request:$it" } ?: request.uri

/**
 * Application Call extension to return [ProblemDetailsContract] with correct content type in ktor
 */
suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    problem: ProblemDetailsContract,
) {
    respondText(
        Json.encodeToString(problem),
        ContentType.Application.ProblemJson,
        status,
    )
}

/** Responds with a Problem Details body for [status], titled by its description. */
private suspend fun ApplicationCall.respondProblem(status: HttpStatusCode, type: String, detail: String) =
    respondProblem(
        status,
        ProblemDetailsContract(
            type = type,
            title = status.description,
            status = status.value,
            detail = detail,
            instance = problemInstance(),
        ),
    )

/** Ktor wraps a body cut off at the limit while it's read in a [BadRequestException]. */
private fun Throwable.isPayloadTooLarge() = generateSequence(this) { it.cause }.any { it is PayloadTooLargeException }

/**
 * Configure status pages for RFC 9457 [ProblemDetailsContract]
 */
fun StatusPagesConfig.configureStatusPages() {
    exception<Throwable> { call, cause ->
        when {
            cause.isPayloadTooLarge() -> {
                logger.debug(cause) { "Request body too large at uri ${call.request.uri}" }
                call.respondProblem(
                    HttpStatusCode.PayloadTooLarge,
                    ProblemDetailsDefaults.BadRequest.TYPE,
                    ProblemDetailsDefaults.PayloadTooLarge.MESSAGE,
                )
            }

            cause is BadRequestException -> {
                logger.debug(cause) { "Bad request at uri ${call.request.uri}" }
                val rootCause = cause.cause ?: cause
                call.respondProblem(
                    HttpStatusCode.BadRequest,
                    ProblemDetailsDefaults.BadRequest.TYPE,
                    rootCause.localizedMessage,
                )
            }

            // No converter accepts the request's Content-Type (missing, or not application/json).
            cause is UnsupportedMediaTypeException || cause is CannotTransformContentToTypeException -> {
                logger.debug(cause) { "Unsupported media type at uri ${call.request.uri}" }
                call.respondProblem(
                    HttpStatusCode.UnsupportedMediaType,
                    ProblemDetailsDefaults.BadRequest.TYPE,
                    ProblemDetailsDefaults.UnsupportedMediaType.MESSAGE,
                )
            }

            cause is OAuthProcessingException -> {
                logger.warn(cause) { "OAuth processing failed at uri ${call.request.uri}" }
                call.respondProblem(
                    HttpStatusCode.Unauthorized,
                    ProblemDetailsDefaults.Unauthorized.TYPE,
                    ProblemDetailsDefaults.Unauthorized.MESSAGE,
                )
            }

            cause is OAuthProviderUnavailableException -> {
                logger.error(cause) { "OAuth provider unavailable at uri ${call.request.uri}" }
                call.respondProblem(
                    HttpStatusCode.BadGateway,
                    ProblemDetailsDefaults.BadGateway.TYPE,
                    ProblemDetailsDefaults.BadGateway.MESSAGE,
                )
            }

            cause is ProblemDetailsException -> {
                logger.debug(cause.cause) { "Problem details in exception" }
                call.respondProblem(
                    cause.statusCode,
                    ProblemDetailsContract(
                        type = cause.type,
                        title = cause.statusCode.description,
                        status = cause.statusCode.value,
                        detail = cause.message,
                        instance = call.problemInstance(),
                        errors = cause.errors,
                    ),
                )
            }

            else -> {
                logger.error(cause) { "Unhandled exception in controller" }
                call.respondProblem(
                    HttpStatusCode.InternalServerError,
                    ProblemDetailsDefaults.ServerError.TYPE,
                    ProblemDetailsDefaults.ServerError.MESSAGE,
                )
            }
        }
    }
}
