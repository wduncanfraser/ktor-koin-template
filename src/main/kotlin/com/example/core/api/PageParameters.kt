package com.example.core.api

import com.example.core.api.exceptions.ProblemDetailsException
import io.ktor.http.HttpStatusCode

/**
 * Resolved, validated paging parameters for list endpoints.
 */
data class PageParameters(val pageSize: Int, val page: Int) {
    companion object {
        const val DEFAULT_PAGE_SIZE = 20
        const val MAX_PAGE_SIZE = 100

        /**
         * Applies defaults to the optional `pageSize`/`page` query parameters and enforces the
         * bounds the OpenAPI spec declares (`pageSize` 1..100, `page` >= 1). Fabrikt generates no
         * validation, so without this a `pageSize=0` would reach the repository and divide by zero.
         *
         * Throws a 400 [ProblemDetailsException] if either value is out of range.
         */
        fun resolve(pageSize: Int?, page: Int?): PageParameters {
            val size = pageSize ?: DEFAULT_PAGE_SIZE
            val number = page ?: 1
            if (size !in 1..MAX_PAGE_SIZE) {
                throw badRequest("pageSize must be between 1 and $MAX_PAGE_SIZE")
            }
            if (number < 1) {
                throw badRequest("page must be at least 1")
            }
            return PageParameters(size, number)
        }

        private fun badRequest(message: String) = ProblemDetailsException(
            type = ProblemDetailsDefaults.BadRequest.TYPE,
            statusCode = HttpStatusCode.BadRequest,
            message = message,
        )
    }
}
