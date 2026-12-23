package com.example.generated.api.models

import kotlin.Int
import kotlin.String
import kotlin.collections.List
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * RFC 9457 compliant error response
 */
@Serializable
public data class ProblemDetailsContract(
  /**
   * URI reference identifying the problem type.
   */
  @SerialName("type")
  public val type: String,
  /**
   * A short, human-readable summary of the problem type.
   */
  @SerialName("title")
  public val title: String,
  /**
   * HTTP status code for this error occurrence.
   */
  @SerialName("status")
  public val status: Int,
  /**
   * Explanation specific to this occurrence of the problem.
   */
  @SerialName("detail")
  public val detail: String,
  /**
   * URI reference identifying the specific occurrence of the problem.
   */
  @SerialName("instance")
  public val instance: String,
  /**
   * The errors in specific parts of the request, one item each. Today they appear on a 400 for a request that doesn't match the API specification and on a 422 for one that breaks a business rule; other statuses may add items with their own codes. A server fault isn't about the request, so a 500 has none.
   */
  @SerialName("errors")
  public val errors: List<ErrorItemContract>? = null,
)
