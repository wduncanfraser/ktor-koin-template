package com.example.generated.api.models

import kotlin.Boolean
import kotlin.Long
import kotlin.String
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A todo item.
 */
@Serializable
public data class TodoResponseContract(
  /**
   * The unique identifier of the Todo list.
   */
  @SerialName("id")
  public val id: String,
  /**
   * The unique identifier of the Todo.
   */
  @SerialName("todoListId")
  public val todoListId: String,
  /**
   * The name of the Todo.
   */
  @SerialName("name")
  public val name: String,
  /**
   * Is the Todo completed.
   */
  @SerialName("completed")
  public val completed: Boolean,
  /**
   * Date and time when the Todo was marked completed.
   */
  @SerialName("completedAt")
  public val completedAt: Instant? = null,
  /**
   * The id of the user who created this todo item.
   */
  @SerialName("createdBy")
  public val createdBy: String,
  /**
   * Date and time which is set automatically when the resource is created.
   */
  @SerialName("createdAt")
  public val createdAt: Instant,
  /**
   * Date and time which updates automatically when the resource is updated.
   */
  @SerialName("updatedAt")
  public val updatedAt: Instant,
  /**
   * The resource's version: 1 when created, and one higher after each update. Its `ETag` is this number in double quotes, so a client can send `If-Match` for an item from a listing without reading it first.
   */
  @SerialName("version")
  public val version: Long,
)
