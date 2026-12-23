package com.example.core.api

import com.example.core.api.exceptions.ProblemDetailsException
import com.example.core.validation.ErrorCode
import com.example.generated.api.models.ErrorItemContract
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.MissingRequestParameterException
import io.ktor.server.plugins.ParameterConversionException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException

/** The 400 for a request that doesn't match the API specification, with an item for each error. */
fun contractViolation(errors: List<ErrorItemContract>, cause: Throwable? = null) = ProblemDetailsException(
    type = ProblemDetailsDefaults.BadRequest.TYPE,
    statusCode = HttpStatusCode.BadRequest,
    message = ProblemDetailsDefaults.BadRequest.CONTRACT_VIOLATION,
    cause = cause,
    errors = errors,
)

/** kotlinx.serialization names the failing element as `at path: $.name`; `$` alone is the whole body. */
private val JSON_PATH = Regex("""at path: \$(\S*)""")

/** A body that ends early fails at the member being read; it's still the body that can't be parsed. */
private const val END_OF_INPUT = "'EOF'"

/**
 * The contract violation for a request Ktor couldn't read: a query parameter by its name, a missing or mistyped body
 * member by its pointer, and anything else as a body that can't be parsed. The library's message is never returned.
 */
@OptIn(ExperimentalSerializationApi::class)
fun BadRequestException.toContractViolation(): ProblemDetailsException {
    val causes = generateSequence<Throwable>(this) { it.cause }
    val missingFields = causes.filterIsInstance<MissingFieldException>().firstOrNull()?.missingFields
    val message = causes.filterIsInstance<SerializationException>().firstOrNull()?.message.orEmpty()
    val path = JSON_PATH.find(message)?.groupValues?.get(1)?.takeUnless { it.isEmpty() || END_OF_INPUT in message }
    val errors = when {
        this is ParameterConversionException -> listOf(parameterError(parameterName, ErrorCode.INVALID_FORMAT))
        this is MissingRequestParameterException -> listOf(parameterError(parameterName, ErrorCode.FIELD_REQUIRED))
        // Members of the request body's top-level object: the contract has no nested objects.
        missingFields != null -> missingFields.map { bodyError(jsonPointer(".$it"), ErrorCode.FIELD_REQUIRED) }
        path != null -> listOf(bodyError(jsonPointer(path), ErrorCode.INVALID_FORMAT))
        else -> listOf(bodyError("", ErrorCode.REQUEST_DESERIALIZATION_ERROR))
    }
    return contractViolation(errors, cause = this)
}

/** The code for a JSON Schema keyword the request failed, as the API names it. */
fun keywordCode(keyword: String): ErrorCode = when (keyword) {
    "required" -> ErrorCode.FIELD_REQUIRED
    "type", "nullable", "format", "pattern" -> ErrorCode.INVALID_FORMAT
    "minLength", "maxLength", "minItems", "maxItems" -> ErrorCode.INVALID_SIZE
    "minimum", "exclusiveMinimum" -> ErrorCode.VALUE_TOO_SMALL
    "maximum", "exclusiveMaximum" -> ErrorCode.VALUE_TOO_LARGE
    else -> ErrorCode.GENERIC_VALIDATION_ERROR
}
