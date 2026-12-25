package com.example.todolist.services

import com.example.core.authorization.AuthorizationError
import com.example.core.authorization.AuthorizationResource
import com.example.core.authorization.AuthorizationResourceType
import com.example.core.authorization.AuthorizationService
import com.example.core.authorization.DeleteTuplesJobHandler
import com.example.core.jobs.JobQueue
import com.example.core.authorization.AuthorizationTuple
import com.example.core.authorization.Permission
import com.example.core.domain.Page
import com.example.core.domain.VersionPrecondition
import com.example.core.idempotency.Idempotency
import com.example.core.idempotency.IdempotencyError
import com.example.core.idempotency.Idempotent
import com.example.core.idempotency.IdempotentRequest
import com.example.core.repository.RepositoryError
import com.example.core.validation.ValidationErrors
import com.example.resultReadSnapshotCoroutine
import com.example.resultTransactionCoroutine
import com.example.todolist.domain.TodoList
import com.example.todolist.domain.TodoListForCreate
import com.example.todolist.domain.TodoListForUpdate
import com.example.todolist.repository.TodoListRepository
import com.example.todolist.validation.validate
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.mapError
import io.github.oshai.kotlinlogging.KotlinLogging
import org.jooq.DSLContext
import java.util.UUID

private val logger = KotlinLogging.logger {}

/**
 * Owns authorization for todo lists themselves.
 *
 * Mutations validate and run their [AuthorizationService.check] *before* opening a DB transaction, so
 * a slow OpenFGA call never holds a pooled connection; tuple writes/deletes still run *inside* the
 * transaction so a failed write rolls the row change back.
 */
class TodoListService(
    private val ctx: DSLContext,
    private val todoListRepository: TodoListRepository,
    private val authorizationService: AuthorizationService,
    private val jobQueue: JobQueue,
    private val idempotency: Idempotency,
) {
    /**
     * Resolves the caller's authorized lists via [AuthorizationService] before opening the DB
     * transaction below — an external call has no business holding a pooled DB connection open.
     * The read-snapshot transaction exists only so the count and paged-select queries see one
     * consistent snapshot of the (already-resolved) authorized id set.
     */
    suspend fun listTodoLists(
        userId: String,
        pageSize: Int,
        page: Long,
    ): TodoListServiceResult<Page<TodoList>> = coroutineBinding {
        val authorizedIds = authorizationService.listResourceIds(
            userId = userId,
            permission = Permission.Common.CAN_READ,
            resourceType = AuthorizationResourceType.TodoList,
        ).mapError { it.toServiceError() }.bind()

        ctx.resultReadSnapshotCoroutine { c ->
            todoListRepository.list(c.dsl(), authorizedIds, pageSize, page)
                .mapError { it.toServiceError() }
        }.bind()
    }

    /**
     * Returns [TodoListServiceError.TodoListNotFound] if no [TodoList] was found.
     */
    suspend fun getTodoList(userId: String, id: UUID): TodoListServiceResult<TodoList> =
        coroutineBinding {
            authorizationService.check(
                userId = userId, permission = Permission.Common.CAN_READ,
                resource = AuthorizationResource.TodoList(id)
            )
                .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(id)) }
                .bind()
            todoListRepository.getById(ctx, id)
                .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(id)) }
                .bind()
        }

    /**
     * Writes the `owner` tuple in the same transaction as the row insert — if the tuple write
     * fails, the whole creation rolls back rather than leaving a committed list nobody can reach.
     *
     * With an [idempotent] request, a retry with its key replays the first response instead of creating again
     * ([Idempotency.run]); the key is stored in the same transaction.
     */
    suspend fun createTodoList(
        userId: String,
        todoListForCreate: TodoListForCreate,
        idempotent: IdempotentRequest<TodoList>? = null,
    ): TodoListServiceResult<Idempotent<TodoList>> = coroutineBinding {
        val _ = todoListForCreate.validate()
            .mapError { TodoListServiceError.ValidationFailed(it) }
            .bind()
        ctx.resultTransactionCoroutine { c ->
            idempotency.run(c.dsl(), idempotent, { it.toServiceError() }) {
                coroutineBinding {
                    val todoList = todoListForCreate.toPersistenceModel(userId)
                    val savedList = todoListRepository.insert(c, todoList).mapError { it.toServiceError() }.bind()
                    authorizationService.writeTuples(listOf(
                        AuthorizationTuple.UserRelation(userId, "owner", AuthorizationResource.TodoList(savedList.id))
                    )).mapError { it.toServiceError() }.bind()
                    savedList
                }
            }
        }.bind()
    }

    /**
     * Reads the list under lock, applies the update in the domain, and writes it guarded by the version read. With a
     * [precondition] (the request's `If-Match`), the version read must meet it, or nothing is written and it's
     * [TodoListServiceError.PreconditionFailed].
     */
    suspend fun updateTodoList(
        userId: String,
        todoListForUpdate: TodoListForUpdate,
        precondition: VersionPrecondition? = null,
    ): TodoListServiceResult<TodoList> = coroutineBinding {
        val _ = todoListForUpdate.validate()
            .mapError { TodoListServiceError.ValidationFailed(it) }
            .bind()
        authorizationService.check(
            userId = userId,
            permission = Permission.Common.CAN_WRITE,
            resource = AuthorizationResource.TodoList(todoListForUpdate.id)
        )
            .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(todoListForUpdate.id)) }
            .bind()
        ctx.resultTransactionCoroutine { c ->
            coroutineBinding {
                val todoList = todoListRepository.getById(c.dsl(), todoListForUpdate.id, lockRecords = true)
                    .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(todoListForUpdate.id)) }
                    .bind()
                precondition.requireMetBy(todoList.version).bind()
                val updatedTodoList = todoList.toPersistenceModel().apply { update(todoListForUpdate) }
                todoListRepository.update(c, updatedTodoList, todoList.version)
                    .mapError { it.toServiceError() }
                    .bind()
            }
        }.bind()
    }

    /**
     * Deletes the row (its todos cascade) and enqueues a [DeleteTuplesJobHandler] in one transaction, so every tuple
     * involving the list (its owner/editor/viewer relations and its todos' `parent_list` links) is deleted after
     * commit, with retries, rather than in the request.
     *
     * With a [precondition] (the request's `If-Match`), the list is read under lock first and its version must meet
     * it, or nothing is deleted and it's [TodoListServiceError.PreconditionFailed].
     */
    suspend fun deleteTodoList(
        userId: String,
        id: UUID,
        precondition: VersionPrecondition? = null,
    ): TodoListServiceResult<Unit> = coroutineBinding {
        authorizationService.check(
            userId = userId,
            permission = Permission.Common.CAN_DELETE,
            resource = AuthorizationResource.TodoList(id)
        )
            .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(id)) }
            .bind()
        ctx.resultTransactionCoroutine { c ->
            coroutineBinding {
                val version = precondition?.let { required ->
                    val todoList = todoListRepository.getById(c.dsl(), id, lockRecords = true)
                        .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(id)) }
                        .bind()
                    required.requireMetBy(todoList.version).bind()
                    todoList.version
                }
                todoListRepository.delete(c, id, version)
                    .mapError { it.toServiceError(TodoListServiceError.TodoListNotFound(id)) }
                    .bind()
                // Its tuples are deleted after commit, by a job committed with the delete.
                val resource = AuthorizationResource.TodoList(id)
                jobQueue.enqueue(c.dsl(), DeleteTuplesJobHandler.KIND, DeleteTuplesJobHandler.payload(resource))
                    .mapError { TodoListServiceError.UnhandledServiceError(it.cause) }
                    .bind()
            }
        }.bind()
    }

    companion object {
        /** Ok if there's no precondition or [version] meets it. */
        private fun VersionPrecondition?.requireMetBy(version: Long): TodoListServiceResult<Unit> =
            if (this == null || isMetBy(version)) Ok(Unit) else Err(TodoListServiceError.PreconditionFailed)

        /**
         * Converts a [RepositoryError] to a [TodoListServiceError]. Takes an optional parameter for explicitly
         * setting the error if the underlying Repository Error is [RepositoryError.RecordNotFound].
         */
        private fun RepositoryError.toServiceError(
            notFoundError: TodoListServiceError? = null,
        ): TodoListServiceError = when (this) {
            RepositoryError.RecordNotFound -> {
                notFoundError ?: run {
                    logger.error { "Unexpected return of RecordNotFound" }
                    TodoListServiceError.UnhandledServiceError(null)
                }
            }

            is RepositoryError.RecordConstraintViolation,
            is RepositoryError.LockTimeout,
            is RepositoryError.UnhandledException,
            -> TodoListServiceError.UnhandledServiceError(cause)
        }

        private fun IdempotencyError.toServiceError(): TodoListServiceError = when (this) {
            IdempotencyError.KeyReused -> TodoListServiceError.IdempotencyKeyReused
            is IdempotencyError.Unexpected -> TodoListServiceError.UnhandledServiceError(cause)
        }

        /**
         * Converts an [AuthorizationError] to a [TodoListServiceError]. Takes an optional parameter for explicitly
         * setting the error if the underlying Authorization Error is [AuthorizationError.NotFound].
         */
        private fun AuthorizationError.toServiceError(
            notFoundError: TodoListServiceError? = null,
        ): TodoListServiceError = when (this) {
            AuthorizationError.NotFound -> notFoundError ?: run {
                logger.error { "Unexpected return of AuthorizationError.NotFound" }
                TodoListServiceError.UnhandledServiceError(null)
            }
            is AuthorizationError.Forbidden -> TodoListServiceError.Forbidden(this.resource, this.permission)
            is AuthorizationError.CheckFailed -> TodoListServiceError.UnhandledServiceError(this.t)
            is AuthorizationError.WriteFailed -> TodoListServiceError.UnhandledServiceError(this.t)
        }
    }
}

sealed interface TodoListServiceError {
    data class TodoListNotFound(val id: UUID) : TodoListServiceError
    data class ValidationFailed(val errors: ValidationErrors) : TodoListServiceError

    /** The request's idempotency key was used before with a different request. */
    data object IdempotencyKeyReused : TodoListServiceError

    /** The list's version doesn't meet the request's precondition, so nothing changed. */
    data object PreconditionFailed : TodoListServiceError
    data class Forbidden(val resource: AuthorizationResource, val permission: Permission) : TodoListServiceError
    data class UnhandledServiceError(val t: Throwable?) : TodoListServiceError
}

typealias TodoListServiceResult<T> = Result<T, TodoListServiceError>
