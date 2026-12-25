package com.example.todolist.api

import com.example.core.api.EntityTags
import com.example.core.api.PageParameters
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.toErrorItems
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.core.api.extensions.idempotencyKeyReused
import com.example.core.api.extensions.idempotentCreate
import com.example.core.api.extensions.preconditionFailed
import com.example.core.api.extensions.requirePrincipal
import com.example.core.api.extensions.respondCreated
import com.example.core.api.extensions.setETag
import com.example.core.api.extensions.toForbiddenMessage
import com.example.core.api.extensions.todoListNotFoundMessage
import com.example.generated.api.controllers.TodoListsController
import com.example.generated.api.controllers.TodoListsTodosController
import com.example.generated.api.controllers.TypedApplicationCall
import com.example.generated.api.models.CreateTodoListRequestContract
import com.example.generated.api.models.CreateTodoRequestContract
import com.example.generated.api.models.ListTodoListsResponseContract
import com.example.generated.api.models.ListTodosResponseContract
import com.example.generated.api.models.TodoListResponseContract
import com.example.generated.api.models.TodoResponseContract
import com.example.generated.api.models.UpdateTodoListRequestContract
import com.example.generated.api.models.UpdateTodoRequestContract
import com.example.todo.api.TodoController
import com.example.todo.services.TodoService
import com.example.todo.api.mappers.TodoContractMapper
import com.example.todo.api.mappers.TodoIdMapper
import com.example.todolist.api.mappers.TodoListContractMapper
import com.example.todolist.api.mappers.TodoListIdMapper
import com.example.todolist.services.TodoListService
import com.example.todolist.services.TodoListServiceError
import com.github.michaelbull.result.getOrThrow
import com.github.michaelbull.result.map
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond

/**
 * Todo-list endpoints call [todoListService] directly. Todo sub-resource endpoints
 * (`*TodoInList`/`*TodosInList`) are pure pass-throughs to [todoService] with no authorization
 * pre-check here — [com.example.todo.services.TodoService] performs its own checks per operation.
 */
class TodoListController(
    private val todoListService: TodoListService,
    private val todoService: TodoService,
) : TodoListsController, TodoListsTodosController {

    override suspend fun listTodoLists(
        pageSize: Int?,
        page: Long?,
        call: TypedApplicationCall<ListTodoListsResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val paging = PageParameters.resolve(pageSize, page)
        val result = todoListService.listTodoLists(userId, paging.pageSize, paging.page)
            .map(TodoListContractMapper::toContract)
            .getOrThrow(::mapListErrorToException)
        call.respondTyped(result)
    }

    override suspend fun createTodoList(
        idempotencyKey: String?,
        createTodoListRequest: CreateTodoListRequestContract,
        call: TypedApplicationCall<TodoListResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val idempotent = idempotencyKey?.let { call.idempotentCreate(userId, it, TodoListContractMapper::toContract) }
        val outcome = todoListService
            .createTodoList(userId, TodoListContractMapper.toDomain(createTodoListRequest), idempotent)
            .getOrThrow(::mapListErrorToException)
        call.respondCreated(outcome, TodoListContractMapper::toContract, TodoListResponseContract::version)
    }

    override suspend fun getTodoList(
        listId: String,
        call: TypedApplicationCall<TodoListResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val result = todoListService.getTodoList(userId, TodoListIdMapper.toDomain(listId))
            .map(TodoListContractMapper::toContract)
            .getOrThrow(::mapListErrorToException)
        call.setETag(result.version)
        call.respondTyped(result)
    }

    override suspend fun updateTodoList(
        ifMatch: String?,
        listId: String,
        updateTodoListRequest: UpdateTodoListRequestContract,
        call: TypedApplicationCall<TodoListResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val result = todoListService.updateTodoList(
            userId,
            TodoListContractMapper.toDomain(listId, updateTodoListRequest),
            EntityTags.parseIfMatch(ifMatch),
        )
            .map(TodoListContractMapper::toContract)
            .getOrThrow(::mapListErrorToException)
        call.setETag(result.version)
        call.respondTyped(result)
    }

    override suspend fun deleteTodoList(ifMatch: String?, listId: String, call: ApplicationCall) {
        val userId = call.requirePrincipal().userId
        todoListService.deleteTodoList(userId, TodoListIdMapper.toDomain(listId), EntityTags.parseIfMatch(ifMatch))
            .getOrThrow(::mapListErrorToException)
        call.respond(HttpStatusCode.NoContent)
    }

    override suspend fun listTodosInList(
        listId: String,
        pageSize: Int?,
        page: Long?,
        completed: Boolean?,
        call: TypedApplicationCall<ListTodosResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val listUuid = TodoListIdMapper.toDomain(listId)
        val paging = PageParameters.resolve(pageSize, page)
        val result = todoService.listTodos(userId, listUuid, paging.pageSize, paging.page, completed)
            .map(TodoContractMapper::toContract)
            .getOrThrow(TodoController::mapErrorToException)
        call.respondTyped(result)
    }

    override suspend fun createTodoInList(
        idempotencyKey: String?,
        listId: String,
        createTodoRequest: CreateTodoRequestContract,
        call: TypedApplicationCall<TodoResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val listUuid = TodoListIdMapper.toDomain(listId)
        val idempotent = idempotencyKey?.let { call.idempotentCreate(userId, it, TodoContractMapper::toContract) }
        val outcome = todoService
            .createTodo(userId, listUuid, TodoContractMapper.toDomain(createTodoRequest), idempotent)
            .getOrThrow(TodoController::mapErrorToException)
        call.respondCreated(outcome, TodoContractMapper::toContract, TodoResponseContract::version)
    }

    override suspend fun getTodoInList(
        listId: String,
        todoId: String,
        call: TypedApplicationCall<TodoResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val listUuid = TodoListIdMapper.toDomain(listId)
        val result = todoService.getTodo(userId, listUuid, TodoIdMapper.toDomain(todoId))
            .map(TodoContractMapper::toContract)
            .getOrThrow(TodoController::mapErrorToException)
        call.setETag(result.version)
        call.respondTyped(result)
    }

    override suspend fun updateTodoInList(
        ifMatch: String?,
        listId: String,
        todoId: String,
        updateTodoRequest: UpdateTodoRequestContract,
        call: TypedApplicationCall<TodoResponseContract>,
    ) {
        val userId = call.requirePrincipal().userId
        val listUuid = TodoListIdMapper.toDomain(listId)
        val todoForUpdate = TodoContractMapper.toDomain(todoId, updateTodoRequest)
        val result = todoService.updateTodo(userId, listUuid, todoForUpdate, EntityTags.parseIfMatch(ifMatch))
            .map(TodoContractMapper::toContract)
            .getOrThrow(TodoController::mapErrorToException)
        call.setETag(result.version)
        call.respondTyped(result)
    }

    override suspend fun deleteTodoInList(
        ifMatch: String?,
        listId: String,
        todoId: String,
        call: ApplicationCall,
    ) {
        val userId = call.requirePrincipal().userId
        val listUuid = TodoListIdMapper.toDomain(listId)
        todoService.deleteTodo(userId, listUuid, TodoIdMapper.toDomain(todoId), EntityTags.parseIfMatch(ifMatch))
            .getOrThrow(TodoController::mapErrorToException)
        call.respond(HttpStatusCode.NoContent)
    }

    companion object {
        private fun mapListErrorToException(error: TodoListServiceError): Throwable = when (error) {
            is TodoListServiceError.TodoListNotFound -> ProblemDetailsException(
                type = ProblemDetailsDefaults.NotFound.TYPE,
                statusCode = HttpStatusCode.NotFound,
                message = todoListNotFoundMessage(error.id),
                cause = null,
            )

            is TodoListServiceError.ValidationFailed -> ProblemDetailsException(
                type = ProblemDetailsDefaults.ValidationFailed.TYPE,
                statusCode = HttpStatusCode.UnprocessableEntity,
                message = ProblemDetailsDefaults.ValidationFailed.MESSAGE,
                cause = null,
                errors = error.errors.toErrorItems(),
            )

            TodoListServiceError.IdempotencyKeyReused -> idempotencyKeyReused()

            TodoListServiceError.PreconditionFailed -> preconditionFailed()

            is TodoListServiceError.Forbidden -> ProblemDetailsException(
                type = ProblemDetailsDefaults.Forbidden.TYPE,
                statusCode = HttpStatusCode.Forbidden,
                message = error.resource.toForbiddenMessage(error.permission),
                cause = null,
            )

            is TodoListServiceError.UnhandledServiceError -> RuntimeException(
                "Unexpected exception",
                error.t,
            )
        }
    }
}
