package com.example.core.api

import com.example.core.validation.ErrorCode

/**
 * Resolved, validated paging parameters for list endpoints.
 */
data class PageParameters(val pageSize: Int, val page: Long) {
    companion object {
        const val DEFAULT_PAGE_SIZE = 20
        const val MAX_PAGE_SIZE = 100

        /**
         * Applies defaults to the optional `pageSize`/`page` query parameters and checks the bounds
         * the OpenAPI spec declares (`pageSize` 1..100, `page` >= 1). `ContractValidation` rejects
         * out-of-range values first; this keeps a `pageSize=0` from reaching the repository (and
         * dividing by zero) on any path that bypasses it.
         *
         * Throws a contract-violation 400 naming each parameter that is out of range.
         */
        fun resolve(pageSize: Int?, page: Long?): PageParameters {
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
