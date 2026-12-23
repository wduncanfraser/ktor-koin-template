package com.example.core.validation

/** One failed rule: [path] is the field's data path (e.g. `.name`), [code] the rule's error code. */
data class FieldValidationError(val path: String, val message: String, val code: ErrorCode)

typealias ValidationErrors = List<FieldValidationError>
