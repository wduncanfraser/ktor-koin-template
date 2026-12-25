package com.example.generated.api.models

import kotlin.Int
import kotlin.Long
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Paginated Results with metadata describing the page
 */
@Serializable
public data class PaginationMetadataContract(
  @SerialName("page")
  public val page: Long,
  @SerialName("pageSize")
  public val pageSize: Int,
  @SerialName("totalPages")
  public val totalPages: Long,
  @SerialName("totalRows")
  public val totalRows: Long,
)
