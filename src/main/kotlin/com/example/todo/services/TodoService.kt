package com.example.todo.services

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
import com.example.todo.domain.Todo
import com.example.todo.domain.TodoForCreate
import com.example.todo.domain.TodoForUpdate
import com.example.todo.repository.TodoRepository
import com.example.todo.validation.validate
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
 * Owns authorization for todos: bulk operations ([listTodos], [createTodo]) check against the parent
 * [AuthorizationResource.TodoList], while operations on an existing todo ([getTodo], [updateTodo],
 * [deleteTodo]) check against the specific [AuthorizationResource.Todo]. Callers (controllers) do
 * not perform their own checks.
 *
 * Checks run *before* the DB transaction opens, so a slow OpenFGA call never holds a pooled
 * connection; tuple writes/deletes still run *inside* it so a failed write rolls the row change back.
 */
class TodoService(
    private val ctx: DSLContext,
    private val todoRepository: TodoRepository,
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
    suspend fun listAllTodos(
        userId: String,
        pageSize: Int,
        page: Long,
        completed: Boolean? = null,
    ): TodoServiceResult<Page<Todo>> = coroutineBinding {
        val authorizedListIds = authorizationService.listResourceIds(
            userId = userId,
            permission = Permission.Common.CAN_READ,
            resourceType = AuthorizationResourceType.TodoList,
        ).mapError { it.toServiceError() }.bind()

        ctx.resultReadSnapshotCoroutine { c ->
            todoRepository.listByAuthorizedListIds(c.dsl(), authorizedListIds, pageSize, page, completed)
                .mapError { it.toServiceError() }
        }.bind()
    }

    /**
     * Checks access before opening the transaction; the read-snapshot transaction exists only so the
     * count and paged-select queries see one consistent snapshot.
     */
    suspend fun listTodos(
        userId: String,
        todoListId: UUID,
        pageSize: Int,
        page: Long,
        completed: Boolean? = null,
    ): TodoServiceResult<Page<Todo>> = coroutineBinding {
        authorizationService.check(userId, Permission.Common.CAN_READ, AuthorizationResource.TodoList(todoListId))
            .mapError { it.toServiceError(TodoServiceError.TodoListNotFound(todoListId)) }
            .bind()
        ctx.resultReadSnapshotCoroutine { c ->
            coroutineBinding {
                todoRepository.list(c.dsl(), todoListId, pageSize, page, completed)
                    .mapError { it.toServiceError() }
                    .bind()
            }
        }.bind()
    }

    /**
     * Returns [TodoServiceError.TodoNotFound] if no [Todo] was found.
     */
    suspend fun getTodo(userId: String, todoListId: UUID, id: UUID): TodoServiceResult<Todo> =
        coroutineBinding {
            authorizationService.check(userId, Permission.Common.CAN_READ, AuthorizationResource.Todo(id, todoListId))
                .mapError { it.toServiceError(TodoServiceError.TodoNotFound(id)) }
                .bind()
            todoRepository.getById(ctx, todoListId, id)
                .mapError { it.toServiceError(TodoServiceError.TodoNotFound(id)) }
                .bind()
        }

    /**
     * Writes the `parent_list` tuple in the same transaction as the row insert — if the tuple write
     * fails, the whole creation rolls back rather than leaving a committed todo nobody can reach.
     *
     * With an [idempotent] request, a retry with its key replays the first response instead of creating again
     * ([Idempotency.run]); the key is stored in the same transaction.
     */
    suspend fun createTodo(
        userId: String,
        todoListId: UUID,
        todoForCreate: TodoForCreate,
        idempotent: IdempotentRequest<Todo>? = null,
    ): TodoServiceResult<Idempotent<Todo>> = coroutineBinding {
        val _ = todoForCreate.validate()
            .mapError { TodoServiceError.ValidationFailed(it) }
            .bind()
        authorizationService.check(
            userId, Permission.Common.CAN_WRITE, AuthorizationResource.TodoList(todoListId),
        )
            .mapError { it.toServiceError(TodoServiceError.TodoListNotFound(todoListId)) }
            .bind()
        ctx.resultTransactionCoroutine { c ->
            idempotency.run(c.dsl(), idempotent, { it.toServiceError() }) {
                coroutineBinding {
                    val todo = todoForCreate.toPersistenceModel(todoListId, userId)
                    val savedTodo = todoRepository.insert(c, todo).mapError {
                        // A todo's only constraints are its generated id and its list's foreign key: the list was
                        // deleted after the check, before its tuples were.
                        if (it is RepositoryError.RecordConstraintViolation) {
                            TodoServiceError.TodoListNotFound(todoListId)
                        } else {
                            it.toServiceError()
                        }
                    }.bind()
                    authorizationService.writeTuples(listOf(
                        AuthorizationTuple.ResourceRelation(
                            child = AuthorizationResource.Todo(savedTodo.id, todoListId),
                            relation = "parent_list",
                            parent = AuthorizationResource.TodoList(todoListId),
                        )
                    )).mapError { it.toServiceError() }.bind()
                    savedTodo
                }
            }
        }.bind()
    }

    /**
     * Reads the todo under lock, applies the update in the domain (which keeps an existing completed date), and writes
     * it guarded by the version read. With a [precondition] (the request's `If-Match`), the version read must meet
     * it, or nothing is written and it's [TodoServiceError.PreconditionFailed].
     */
    suspend fun updateTodo(
        userId: String,
        todoListId: UUID,
        todoForUpdate: TodoForUpdate,
        precondition: VersionPrecondition? = null,
    ): TodoServiceResult<Todo> = coroutineBinding {
        val _ = todoForUpdate.validate()
            .mapError { TodoServiceError.ValidationFailed(it) }
            .bind()
        authorizationService.check(
            userId, Permission.Common.CAN_WRITE, AuthorizationResource.Todo(todoForUpdate.id, todoListId),
        )
            .mapError { it.toServiceError(TodoServiceError.TodoNotFound(todoForUpdate.id)) }
            .bind()
        ctx.resultTransactionCoroutine { c ->
            coroutineBinding {
                val todo = todoRepository.getById(c.dsl(), todoListId, todoForUpdate.id, lockRecords = true)
                    .mapError { it.toServiceError(notFoundError = TodoServiceError.TodoNotFound(todoForUpdate.id)) }
                    .bind()
                precondition.requireMetBy(todo.version).bind()
                val updatedTodo = todo.toPersistenceModel().apply { update(todoForUpdate) }
                todoRepository.update(c, updatedTodo, todo.version)
                    .mapError { it.toServiceError() }
                    .bind()
            }
        }.bind()
    }

    /**
     * Deletes the row and enqueues a [DeleteTuplesJobHandler] in one transaction, so the todo's tuples are deleted
     * after commit, with retries, rather than in the request.
     *
     * With a [precondition] (the request's `If-Match`), the todo is read under lock first and its version must meet
     * it, or nothing is deleted and it's [TodoServiceError.PreconditionFailed].
     */
    suspend fun deleteTodo(
        userId: String,
        todoListId: UUID,
        id: UUID,
        precondition: VersionPrecondition? = null,
    ): Result<Unit, TodoServiceError> = coroutineBinding {
        authorizationService.check(
            userId, Permission.Common.CAN_DELETE, AuthorizationResource.Todo(id, todoListId),
        )
            .mapError { it.toServiceError(TodoServiceError.TodoNotFound(id)) }
            .bind()
        ctx.resultTransactionCoroutine { c ->
            coroutineBinding {
                val version = precondition?.let { required ->
                    val todo = todoRepository.getById(c.dsl(), todoListId, id, lockRecords = true)
                        .mapError { it.toServiceError(TodoServiceError.TodoNotFound(id)) }
                        .bind()
                    required.requireMetBy(todo.version).bind()
                    todo.version
                }
                todoRepository.delete(c, todoListId, id, version)
                    .mapError { it.toServiceError(TodoServiceError.TodoNotFound(id)) }
                    .bind()
                // Its tuples are deleted after commit, by a job committed with the delete.
                val resource = AuthorizationResource.Todo(id, todoListId)
                jobQueue.enqueue(c.dsl(), DeleteTuplesJobHandler.KIND, DeleteTuplesJobHandler.payload(resource))
                    .mapError { TodoServiceError.UnhandledServiceError(it.cause) }
                    .bind()
            }
        }.bind()
    }

    companion object {
        /** Ok if there's no precondition or [version] meets it. */
        private fun VersionPrecondition?.requireMetBy(version: Long): TodoServiceResult<Unit> =
            if (this == null || isMetBy(version)) Ok(Unit) else Err(TodoServiceError.PreconditionFailed)

        /**
         * Converts a [RepositoryError] to a [TodoServiceError]. Takes an optional parameter for explicitly
         * setting the error if the underlying Repository Error is [RepositoryError.RecordNotFound].
         */
        private fun RepositoryError.toServiceError(
            notFoundError: TodoServiceError? = null,
        ): TodoServiceError {
            return when (this) {
                RepositoryError.RecordNotFound -> {
                    notFoundError ?: run {
                        logger.error { "Unexpected return of RecordNotFound" }
                        TodoServiceError.UnhandledServiceError(null)
                    }
                }

                is RepositoryError.RecordConstraintViolation,
                is RepositoryError.LockTimeout,
                is RepositoryError.UnhandledException,
                -> TodoServiceError.UnhandledServiceError(cause)
            }
        }

        private fun IdempotencyError.toServiceError(): TodoServiceError = when (this) {
            IdempotencyError.KeyReused -> TodoServiceError.IdempotencyKeyReused
            is IdempotencyError.Unexpected -> TodoServiceError.UnhandledServiceError(cause)
        }

        /**
         * Converts an [AuthorizationError] to a [TodoServiceError]. Takes an optional parameter for explicitly
         * setting the error if the underlying Authorization Error is [AuthorizationError.NotFound].
         */
        private fun AuthorizationError.toServiceError(
            notFoundError: TodoServiceError? = null,
        ): TodoServiceError = when (this) {
            AuthorizationError.NotFound -> notFoundError ?: run {
                logger.error { "Unexpected return of AuthorizationError.NotFound" }
                TodoServiceError.UnhandledServiceError(null)
            }
            is AuthorizationError.Forbidden -> TodoServiceError.Forbidden(this.resource, this.permission)
            is AuthorizationError.CheckFailed -> TodoServiceError.UnhandledServiceError(this.t)
            is AuthorizationError.WriteFailed -> TodoServiceError.UnhandledServiceError(this.t)
        }
    }
}

sealed interface TodoServiceError {
    data class TodoNotFound(val id: UUID) : TodoServiceError
    data class TodoListNotFound(val id: UUID) : TodoServiceError
    data class ValidationFailed(val errors: ValidationErrors) : TodoServiceError

    /** The request's idempotency key was used before with a different request. */
    data object IdempotencyKeyReused : TodoServiceError

    /** The todo's version doesn't meet the request's precondition, so nothing changed. */
    data object PreconditionFailed : TodoServiceError
    data class Forbidden(val resource: AuthorizationResource, val permission: Permission) : TodoServiceError
    data class UnhandledServiceError(val t: Throwable?) : TodoServiceError
}

typealias TodoServiceResult<T> = Result<T, TodoServiceError>
