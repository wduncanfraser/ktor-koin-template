package com.example.generated.api.models

import kotlin.String
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A single error in the request that caused the problem. At most one of `pointer`, `parameter` and `header` names its source; an item with none of them is about the request as a whole.
 */
@Serializable
public data class ErrorItemContract(
  /**
   * JSON Pointer (RFC 6901) to the member of the request body that caused the error, which may be a required member that is absent. The empty string is the whole body, e.g. for a body that can't be parsed: check whether the member is present, not whether it is truthy.
   */
  @SerialName("pointer")
  public val pointer: String? = null,
  /**
   * The name of the query or path parameter that caused the error.
   */
  @SerialName("parameter")
  public val parameter: String? = null,
  /**
   * The name of the header that caused the error.
   */
  @SerialName("header")
  public val `header`: String? = null,
  /**
   * A human-readable explanation of the error. It may change; match on `code`.
   */
  @SerialName("detail")
  public val detail: String,
  /**
   * A machine-readable error code.
   *
   * The list below contains all possible codes. As new codes are added, this list will be updated. An unknown
   * code is one added after the client was built: handle it by showing `detail`, and don't assume it is a
   * validation error.
   *
   * - `FIELD_REQUIRED`: A required field or parameter is missing
   * - `GENERIC_VALIDATION_ERROR`: The value is invalid for a reason no other validation code describes
   * - `IDEMPOTENCY_KEY_REUSED`: The `Idempotency-Key` was already used for a different request
   * - `INVALID_FORMAT`: The value has the wrong type or could not be converted to the expected format
   * - `INVALID_SIZE`: The length of the value is not within constraints
   * - `REQUEST_DESERIALIZATION_ERROR`: The request body could not be parsed
   * - `VALUE_TOO_LARGE`: The value is above the maximum allowed
   * - `VALUE_TOO_SMALL`: The value is below the minimum allowed
   */
  @SerialName("code")
  public val code: String,
)
