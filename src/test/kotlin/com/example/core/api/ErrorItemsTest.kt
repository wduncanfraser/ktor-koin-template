package com.example.core.api

import com.example.core.validation.ErrorCode
import com.example.core.validation.FieldValidationError
import com.example.generated.api.models.ErrorItemContract
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ErrorItemsTest : FunSpec({
    listOf(
        "" to "",
        ".name" to "/name",
        ".items[0].city" to "/items/0/city",
        ".a/b.c~d" to "/a~1b/c~0d",
    ).forEach { (path, pointer) ->
        test("data path '$path' is the JSON Pointer '$pointer'") {
            jsonPointer(path) shouldBe pointer
        }
    }

    test("a failed rule keeps its own message and code") {
        val errors = listOf(FieldValidationError(".name", "Must have at most 255 characters.", ErrorCode.INVALID_SIZE))
        errors.toErrorItems() shouldBe listOf(
            ErrorItemContract(pointer = "/name", detail = "Must have at most 255 characters.", code = "INVALID_SIZE"),
        )
    }
})
