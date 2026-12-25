package com.example.generated.api.controllers

import com.example.generated.api.models.CreateTodoRequestContract
import com.example.generated.api.models.ListTodosResponseContract
import com.example.generated.api.models.TodoResponseContract
import com.example.generated.api.models.UpdateTodoRequestContract
import io.ktor.http.Headers
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.MissingRequestParameterException
import io.ktor.server.plugins.ParameterConversionException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.`get`
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.util.converters.ConversionService
import io.ktor.util.converters.DefaultConversionService
import io.ktor.util.reflect.typeInfo
import kotlin.Any
import kotlin.Boolean
import kotlin.Int
import kotlin.Long
import kotlin.String

public interface TodoListsTodosController {
  /**
   * List all todos in a todo list
   *
   * Route is expected to respond with [com.example.generated.api.models.ListTodosResponseContract].
   * Use [com.example.generated.api.controllers.TypedApplicationCall.respondTyped] to send the response.
   *
   * @param listId The unique identifier of the Todo list.
   * @param pageSize The number of items to return in a single request.
   * @param page The page number of results to return.
   * @param completed Filter for todos to only list completed vs incomplete records.
   * @param call Decorated ApplicationCall with additional typed respond methods
   */
  public suspend fun listTodosInList(
    listId: String,
    pageSize: Int?,
    page: Long?,
    completed: Boolean?,
    call: TypedApplicationCall<ListTodosResponseContract>,
  )

  /**
   * Create a todo in a todo list
   *
   * Route is expected to respond with [com.example.generated.api.models.TodoResponseContract].
   * Use [com.example.generated.api.controllers.TypedApplicationCall.respondTyped] to send the response.
   *
   * @param createTodoRequest The request body for creating a Todo.
   * @param listId The unique identifier of the Todo list.
   * @param idempotencyKey Makes the create safe to retry. The first request with a key creates the resource; a retry with the same key and the same body (byte for byte) gets the first response again and creates nothing. Reusing a key with a different body, or on another endpoint, is a 422 with the `IDEMPOTENCY_KEY_REUSED` code. Keys are scoped to the user and remembered for 24 hours by default. A request that fails isn't remembered, so it can be retried with the same key.
   * @param call Decorated ApplicationCall with additional typed respond methods
   */
  public suspend fun createTodoInList(
    idempotencyKey: String?,
    listId: String,
    createTodoRequest: CreateTodoRequestContract,
    call: TypedApplicationCall<TodoResponseContract>,
  )

  /**
   * Get a todo in a todo list
   *
   * Route is expected to respond with [com.example.generated.api.models.TodoResponseContract].
   * Use [com.example.generated.api.controllers.TypedApplicationCall.respondTyped] to send the response.
   *
   * @param listId The unique identifier of the Todo list.
   * @param todoId The unique identifier of the Todo.
   * @param call Decorated ApplicationCall with additional typed respond methods
   */
  public suspend fun getTodoInList(
    listId: String,
    todoId: String,
    call: TypedApplicationCall<TodoResponseContract>,
  )

  /**
   * Update a todo in a todo list
   *
   * Route is expected to respond with [com.example.generated.api.models.TodoResponseContract].
   * Use [com.example.generated.api.controllers.TypedApplicationCall.respondTyped] to send the response.
   *
   * @param updateTodoRequest The request body for updating a Todo.
   * @param listId The unique identifier of the Todo list.
   * @param todoId The unique identifier of the Todo.
   * @param ifMatch Makes the change conditional on the resource's version (RFC 9110). Send the `ETag` from the response the client last read, or `*` to require only that the resource exists. Comparison is strong, so a weak tag (`W/"3"`) never matches. If no listed tag matches the current version, nothing changes and the response is a 412. Without the header, the change applies whatever the version.
   * @param call Decorated ApplicationCall with additional typed respond methods
   */
  public suspend fun updateTodoInList(
    ifMatch: String?,
    listId: String,
    todoId: String,
    updateTodoRequest: UpdateTodoRequestContract,
    call: TypedApplicationCall<TodoResponseContract>,
  )

  /**
   * Delete a todo in a todo list
   *
   * Route is expected to respond with status 204.
   * Use [respond] to send the response.
   *
   * @param listId The unique identifier of the Todo list.
   * @param todoId The unique identifier of the Todo.
   * @param ifMatch Makes the change conditional on the resource's version (RFC 9110). Send the `ETag` from the response the client last read, or `*` to require only that the resource exists. Comparison is strong, so a weak tag (`W/"3"`) never matches. If no listed tag matches the current version, nothing changes and the response is a 412. Without the header, the change applies whatever the version.
   * @param call The Ktor application call
   */
  public suspend fun deleteTodoInList(
    ifMatch: String?,
    listId: String,
    todoId: String,
    call: ApplicationCall,
  )

  public companion object {
    /**
     * Mounts all routes for the TodoListsTodos resource
     *
     * - GET /todo-lists/{list-id}/todos List all todos in a todo list
     * - POST /todo-lists/{list-id}/todos Create a todo in a todo list
     * - GET /todo-lists/{list-id}/todos/{todo-id} Get a todo in a todo list
     * - PUT /todo-lists/{list-id}/todos/{todo-id} Update a todo in a todo list
     * - DELETE /todo-lists/{list-id}/todos/{todo-id} Delete a todo in a todo list
     */
    public fun Route.todoListsTodosRoutes(controller: TodoListsTodosController) {
      `get`("/todo-lists/{list-id}/todos") {
        val listId = call.parameters.getTypedOrFail<kotlin.String>("list-id")
        val pageSize = call.request.queryParameters.getTyped<kotlin.Int>("pageSize")
        val page = call.request.queryParameters.getTyped<kotlin.Long>("page")
        val completed = call.request.queryParameters.getTyped<kotlin.Boolean>("completed")
        controller.listTodosInList(listId, pageSize, page, completed, TypedApplicationCall(call))
      }
      post("/todo-lists/{list-id}/todos") {
        val listId = call.parameters.getTypedOrFail<kotlin.String>("list-id")
        val idempotencyKey = call.request.headers["Idempotency-Key"]
        val createTodoRequest = call.receive<CreateTodoRequestContract>()
        controller.createTodoInList(idempotencyKey, listId, createTodoRequest, TypedApplicationCall(call))
      }
      `get`("/todo-lists/{list-id}/todos/{todo-id}") {
        val listId = call.parameters.getTypedOrFail<kotlin.String>("list-id")
        val todoId = call.parameters.getTypedOrFail<kotlin.String>("todo-id")
        controller.getTodoInList(listId, todoId, TypedApplicationCall(call))
      }
      put("/todo-lists/{list-id}/todos/{todo-id}") {
        val listId = call.parameters.getTypedOrFail<kotlin.String>("list-id")
        val todoId = call.parameters.getTypedOrFail<kotlin.String>("todo-id")
        val ifMatch = call.request.headers["If-Match"]
        val updateTodoRequest = call.receive<UpdateTodoRequestContract>()
        controller.updateTodoInList(ifMatch, listId, todoId, updateTodoRequest, TypedApplicationCall(call))
      }
      delete("/todo-lists/{list-id}/todos/{todo-id}") {
        val listId = call.parameters.getTypedOrFail<kotlin.String>("list-id")
        val todoId = call.parameters.getTypedOrFail<kotlin.String>("todo-id")
        val ifMatch = call.request.headers["If-Match"]
        controller.deleteTodoInList(ifMatch, listId, todoId, call)
      }
    }

    /**
     * Gets parameter value associated with this name or null if the name is not present.
     * Converting to type R using ConversionService.
     *
     * Throws:
     *   ParameterConversionException - when conversion from String to R fails
     */
    private inline fun <reified R : Any> Parameters.getTyped(name: String, conversionService: ConversionService = DefaultConversionService): R? {
      val values = getAll(name) ?: return null
      val typeInfo = typeInfo<R>()
      return try {
          @Suppress("UNCHECKED_CAST")
          conversionService.fromValues(values, typeInfo) as R
      } catch (cause: Exception) {
          throw ParameterConversionException(name, typeInfo.type.simpleName ?: typeInfo.type.toString(), cause)
      }
    }

    /**
     * Gets parameter value associated with this name or throws if the name is not present.
     * Converting to type R using ConversionService.
     *
     * Throws:
     *   MissingRequestParameterException - when parameter is missing
     *   ParameterConversionException - when conversion from String to R fails
     */
    private inline fun <reified R : Any> Parameters.getTypedOrFail(name: String, conversionService: ConversionService = DefaultConversionService): R {
      val values = getAll(name) ?: throw MissingRequestParameterException(name)
      val typeInfo = typeInfo<R>()
      return try {
          @Suppress("UNCHECKED_CAST")
          conversionService.fromValues(values, typeInfo) as R
      } catch (cause: Exception) {
          throw ParameterConversionException(name, typeInfo.type.simpleName ?: typeInfo.type.toString(), cause)
      }
    }

    /**
     * Gets first value from the list of values associated with a name.
     *
     * Throws:
     *   BadRequestException - when the name is not present
     */
    private fun Headers.getOrFail(name: String): String = this[name] ?: throw BadRequestException("Header " + name + " is required")
  }
}
