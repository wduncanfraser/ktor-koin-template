package com.example.core.api

import com.example.core.validation.ErrorCode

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
         * Throws a contract-violation 400 naming each parameter that is out of range.
         */
        fun resolve(pageSize: Int?, page: Int?): PageParameters {
            val size = pageSize ?: DEFAULT_PAGE_SIZE
            val number = page ?: 1
            val errors = buildList {
                if (size < 1) add(parameterError("pageSize", ErrorCode.VALUE_TOO_SMALL))
                if (size > MAX_PAGE_SIZE) add(parameterError("pageSize", ErrorCode.VALUE_TOO_LARGE))
                if (number < 1) add(parameterError("page", ErrorCode.VALUE_TOO_SMALL))
            }
            if (errors.isNotEmpty()) throw contractViolation(errors)
            return PageParameters(size, number)
        }
    }
}
