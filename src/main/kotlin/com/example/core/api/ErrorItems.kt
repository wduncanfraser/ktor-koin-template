package com.example.core.api

import com.example.core.validation.ErrorCode
import com.example.core.validation.ValidationErrors
import com.example.generated.api.models.ErrorItemContract

/**
 * The detail of an error item in a contract-violation 400: fixed per code, whichever library caught the violation,
 * so an upgrade can't change the API's error output.
 */
fun ErrorCode.contractDetail(): String = when (this) {
    ErrorCode.FIELD_REQUIRED -> "Is required."
    ErrorCode.INVALID_FORMAT -> "Has an invalid type or format."
    ErrorCode.INVALID_SIZE -> "Does not meet the length constraint."
    ErrorCode.VALUE_TOO_SMALL -> "Is below the minimum."
    ErrorCode.VALUE_TOO_LARGE -> "Is above the maximum."
    ErrorCode.REQUEST_DESERIALIZATION_ERROR -> "Could not be parsed as JSON."
    ErrorCode.GENERIC_VALIDATION_ERROR -> "Is invalid."
    ErrorCode.IDEMPOTENCY_KEY_REUSED -> "Was already used for a different request."
}

/** A contract violation in a member of the request body, located by its JSON Pointer (`""` is the whole body). */
fun bodyError(pointer: String, code: ErrorCode) =
    ErrorItemContract(pointer = pointer, detail = code.contractDetail(), code = code.name)

/** A contract violation in a query or path parameter. */
fun parameterError(name: String, code: ErrorCode) =
    ErrorItemContract(parameter = name, detail = code.contractDetail(), code = code.name)

/** A contract violation in a request header, or a header the request can't use (such as a reused idempotency key). */
fun headerError(name: String, code: ErrorCode) =
    ErrorItemContract(header = name, detail = code.contractDetail(), code = code.name)

/** The error items for failed business rules, with each rule's own message. */
fun ValidationErrors.toErrorItems(): List<ErrorItemContract> = map {
    ErrorItemContract(pointer = jsonPointer(it.path), detail = it.message, code = it.code.name)
}

private val ARRAY_INDEX = Regex("""\[(\d+)]""")

/**
 * The RFC 6901 pointer for a data path such as `.name` or `.items[0].city` (konform's and kotlinx.serialization's
 * notation, without the leading `$`). An empty path is the whole body, `""`.
 */
fun jsonPointer(dataPath: String): String = ARRAY_INDEX.replace(dataPath, ".$1")
    .split('.')
    .filter { it.isNotEmpty() }
    .joinToString("") { "/" + it.replace("~", "~0").replace("/", "~1") }
