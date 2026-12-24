package com.example.config

import com.atlassian.oai.validator.OpenApiInteractionValidator
import com.atlassian.oai.validator.model.Request
import com.atlassian.oai.validator.model.SimpleRequest
import com.atlassian.oai.validator.report.LevelResolver
import com.atlassian.oai.validator.report.ValidationReport
import com.example.core.api.bodyError
import com.example.core.api.contractViolation
import com.example.core.api.headerError
import com.example.core.api.keywordCode
import com.example.core.api.parameterError
import com.example.core.validation.ErrorCode
import com.example.generated.api.models.ErrorItemContract
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText

/**
 * The classpath path of the bundled specification, built from `contracts/` by `contracts/build.sh`. The integration
 * tests check responses against it too.
 */
const val SPECIFICATION = "/openapi/todo.yaml"

private const val BODY_SCHEMA = "validation.request.body.schema."
private const val PARAMETER_SCHEMA = "validation.request.parameter.schema."
private const val INVALID_JSON = "invalidJson"

class ContractValidationConfig {
    /** The path the specification's paths are relative to, such as `/api/v1`. */
    var basePath: String = ""
}

/**
 * Checks each request against the bundled OpenAPI specification before a controller sees it, so a request that breaks
 * the contract (a name too long, a page size out of range) is a 400 naming the field. The generated controllers
 * validate nothing themselves.
 *
 * Only the query parameters, the headers the specification declares and a JSON body are judged here. The rest is left
 * to what already answers it: an unknown path or method (404 or 405, from routing), a body that isn't JSON (415) or is
 * too large (413), and a missing body member, which deserialization reports by name (the validator names only the
 * object missing it). Members the specification doesn't define are accepted, as JSON Schema allows. Install
 * `DoubleReceive` first: the body is read here and again by the controller.
 */
val ContractValidation = createRouteScopedPlugin("ContractValidation", ::ContractValidationConfig) {
    val specification = checkNotNull(ContractValidationConfig::class.java.getResource(SPECIFICATION)) {
        "$SPECIFICATION is missing from the classpath"
    }.readText()
    val validator = OpenApiInteractionValidator.createForInlineApiSpecification(specification)
        .withBasePathOverride(pluginConfig.basePath)
        .withLevelResolver(
            LevelResolver.create()
                .withLevel("validation.schema.additionalProperties", ValidationReport.Level.IGNORE)
                .build(),
        )
        .build()

    onCall { call ->
        val errors = validator.validateRequest(call.toValidatorRequest()).messages.mapNotNull { it.toErrorItem() }
        if (errors.isNotEmpty()) throw contractViolation(errors)
    }
}

private suspend fun ApplicationCall.toValidatorRequest(): Request {
    val builder = SimpleRequest.Builder(request.httpMethod.value, request.path())
    request.queryParameters.forEach { name, values -> builder.withQueryParam(name, values) }
    request.headers.forEach { name, values -> builder.withHeader(name, values) }
    val contentType = request.contentType()
    if (contentType.match(ContentType.Application.Json)) {
        builder.withContentType(contentType.toString()).withBody(receiveText())
    }
    return builder.build()
}

/** The error item for a finding this plugin answers, or null for one left to the rest of the stack. */
private fun ValidationReport.Message.toErrorItem(): ErrorItemContract? {
    val parameter = context.flatMap { it.parameter }.map { it.name }.orElse(null)
    val inHeader = context.flatMap { it.parameter }.map { it.`in` == "header" }.orElse(false)
    val parameterItem: (String, ErrorCode) -> ErrorItemContract = if (inHeader) ::headerError else ::parameterError
    val pointer = context.flatMap { it.pointers }.map { it.instance }.orElse("")
    return when {
        key == BODY_SCHEMA + INVALID_JSON -> bodyError("", ErrorCode.REQUEST_DESERIALIZATION_ERROR)
        key == BODY_SCHEMA + "required" -> null
        key.startsWith(BODY_SCHEMA) -> bodyError(pointer, keywordCode(key.removePrefix(BODY_SCHEMA)))
        parameter == null -> null
        key == PARAMETER_SCHEMA + INVALID_JSON -> parameterItem(parameter, ErrorCode.INVALID_FORMAT)
        key.startsWith(PARAMETER_SCHEMA) -> parameterItem(parameter, keywordCode(key.removePrefix(PARAMETER_SCHEMA)))
        key == "validation.request.parameter.query.missing" -> parameterError(parameter, ErrorCode.FIELD_REQUIRED)
        else -> null
    }
}
