package com.example.core.api

import com.example.core.api.exceptions.ProblemDetailsException
import com.example.core.validation.ErrorCode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode

class PageParametersTest : FunSpec({
    test("applies defaults when both are absent") {
        PageParameters.resolve(null, null) shouldBe PageParameters(pageSize = 20, page = 1)
    }

    test("accepts the bounds") {
        PageParameters.resolve(1, 1) shouldBe PageParameters(pageSize = 1, page = 1)
        PageParameters.resolve(100, 7) shouldBe PageParameters(pageSize = 100, page = 7)
    }

    listOf(
        Triple(0, 1, parameterError("pageSize", ErrorCode.VALUE_TOO_SMALL)),
        Triple(-1, 1, parameterError("pageSize", ErrorCode.VALUE_TOO_SMALL)),
        Triple(101, 1, parameterError("pageSize", ErrorCode.VALUE_TOO_LARGE)),
        Triple(20, 0, parameterError("page", ErrorCode.VALUE_TOO_SMALL)),
        Triple(20, -3, parameterError("page", ErrorCode.VALUE_TOO_SMALL)),
    ).forEach { (pageSize, page, error) ->
        test("rejects pageSize=$pageSize page=$page with a 400 naming the parameter") {
            val e = shouldThrow<ProblemDetailsException> { PageParameters.resolve(pageSize, page.toLong()) }
            e.statusCode shouldBe HttpStatusCode.BadRequest
            e.type shouldBe ProblemDetailsDefaults.BadRequest.TYPE
            e.message shouldBe ProblemDetailsDefaults.BadRequest.CONTRACT_VIOLATION
            e.errors shouldBe listOf(error)
        }
    }

    test("names both parameters when both are out of range") {
        val e = shouldThrow<ProblemDetailsException> { PageParameters.resolve(0, 0L) }
        e.errors?.map { it.parameter } shouldBe listOf("pageSize", "page")
    }
})
