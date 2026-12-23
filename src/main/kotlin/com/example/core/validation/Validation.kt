package com.example.core.validation

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.konform.validation.Invalid
import io.konform.validation.Valid
import io.konform.validation.ValidationResult

fun <T> ValidationResult<T>.toResult(): Result<T, ValidationErrors> = when (this) {
    is Valid -> Ok(value)
    // Every rule sets its ErrorCode as the constraint's userContext.
    is Invalid -> Err(
        errors.map {
            val code = it.userContext as? ErrorCode ?: ErrorCode.GENERIC_VALIDATION_ERROR
            FieldValidationError(it.dataPath, it.message, code)
        },
    )
}

fun ValidationErrors.format(): String = joinToString("; ") { "${it.path}: ${it.message}" }
