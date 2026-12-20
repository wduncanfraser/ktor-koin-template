package com.example.core.api

import com.example.core.api.exceptions.ProblemDetailsException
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

    listOf(0 to 1, -1 to 1, 101 to 1, 20 to 0, 20 to -3).forEach { (pageSize, page) ->
        test("rejects pageSize=$pageSize page=$page with a 400") {
            val e = shouldThrow<ProblemDetailsException> { PageParameters.resolve(pageSize, page) }
            e.statusCode shouldBe HttpStatusCode.BadRequest
            e.type shouldBe ProblemDetailsDefaults.BadRequest.TYPE
        }
    }
})
