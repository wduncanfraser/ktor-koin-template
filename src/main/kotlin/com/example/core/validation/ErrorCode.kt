package com.example.core.validation

/** Machine-readable error codes: the `code` of an error item, as the API contract lists them. */
enum class ErrorCode {
    FIELD_REQUIRED,
    GENERIC_VALIDATION_ERROR,
    IDEMPOTENCY_KEY_REUSED,
    INVALID_FORMAT,
    INVALID_SIZE,
    REQUEST_DESERIALIZATION_ERROR,
    VALUE_TOO_LARGE,
    VALUE_TOO_SMALL,
}
