package com.example

import com.atlassian.oai.validator.OpenApiInteractionValidator
import com.atlassian.oai.validator.model.Request
import com.atlassian.oai.validator.model.Response
import com.atlassian.oai.validator.model.SimpleResponse
import com.atlassian.oai.validator.report.ValidationReport
import com.example.config.SPECIFICATION
import io.ktor.client.plugins.api.*
import io.ktor.client.statement.*
import io.ktor.http.*

/**
 * Checks responses against the bundled specification, the one requests are checked against. The generated controllers
 * type only the success body, so this is what catches a wrong status, a missing `ETag`, an undocumented member, or a
 * Problem built outside a controller that doesn't match the contract.
 */
object ResponseContract {
    private const val BASE_PATH = "/api/v1"

    /**
     * Findings that mean the request matched no operation: routing answers those (404, 405), and the tests that send
     * them assert the response themselves.
     */
    private val UNRESOLVED = setOf("validation.request.path.missing", "validation.request.operation.notAllowed")

    private val specification =
        checkNotNull(ResponseContract::class.java.getResource(SPECIFICATION)) { "$SPECIFICATION is missing" }.readText()

    private val validator = OpenApiInteractionValidator.createForInlineApiSpecification(specification)
        .withBasePathOverride(BASE_PATH)
        .build()

    /**
     * The ways [response] to [method] [path] breaks the contract. A path outside [BASE_PATH], which the specification
     * doesn't describe, and a request that matches no operation have none.
     */
    fun violations(method: HttpMethod, path: String, response: Response): List<ValidationReport.Message> {
        val messages = if (path.startsWith("$BASE_PATH/")) {
            validator.validateResponse(path, Request.Method.valueOf(method.value), response).messages
        } else {
            emptyList()
        }
        return if (messages.any { it.key in UNRESOLVED }) {
            emptyList()
        } else {
            messages.filter { it.level == ValidationReport.Level.ERROR }
        }
    }
}

/**
 * Fails the request with an [AssertionError] when its response breaks the contract (see [ResponseContract]). Installed
 * on every integration-test client; a test that has to receive an off-contract response needs a client without it.
 */
val ResponseContractValidation = createClientPlugin("ResponseContractValidation") {
    onResponse { response ->
        val request = response.call.request
        val call = "${request.method.value} ${request.url.encodedPath} → ${response.status}"
        val body = response.bodyAsText()
        val builder = SimpleResponse.Builder(response.status.value)
        response.headers.forEach { name, values -> builder.withHeader(name, values) }
        response.contentType()?.let { builder.withContentType(it.toString()) }
        if (body.isNotEmpty()) builder.withBody(body)
        val violations = ResponseContract.violations(request.method, request.url.encodedPath, builder.build())
        if (violations.isNotEmpty()) {
            throw AssertionError(
                buildString {
                    appendLine("$call breaks the contract:")
                    violations.forEach { appendLine("  ${it.key}: ${it.message}") }
                    append("Body: $body")
                },
            )
        }
    }
}
