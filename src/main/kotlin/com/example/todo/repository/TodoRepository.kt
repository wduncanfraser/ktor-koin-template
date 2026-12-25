package com.example.todo.repository

import com.example.core.domain.Page
import com.example.core.repository.RepositoryConsts
import com.example.core.repository.RepositoryResult
import com.example.core.repository.PaginationUtil
import com.example.core.repository.mapExpectingOne
import com.example.core.repository.runWrappingError
import com.example.core.repository.toNotFoundIfNull
import com.example.generated.db.tables.references.TODO
import com.example.todo.domain.Todo
import com.example.todo.domain.TodoForSave
import com.example.todo.repository.mappers.TodoMapper
import com.github.michaelbull.result.Ok
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.Condition
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Duration
import java.util.UUID

class TodoRepository {
    /**
     * Must run in a REPEATABLE READ transaction so the count and page come from one snapshot
     * (services use [com.example.resultReadSnapshotCoroutine]).
     */
    suspend fun list(
        ctx: DSLContext,
        todoListId: UUID,
        pageSize: Int,
        page: Long,
        completed: Boolean? = null,
    ): RepositoryResult<Page<Todo>> {
        var conditions = TODO.TODO_LIST_ID.eq(todoListId)
        if (completed == true) {
            conditions = conditions.and(TODO.COMPLETED_AT.isNotNull)
        } else if (completed == false) {
            conditions = conditions.and(TODO.COMPLETED_AT.isNull)
        }
        return listPaged(ctx, conditions, pageSize, page)
    }

    /**
     * Must run in a REPEATABLE READ transaction so the count and page come from one snapshot
     * (services use [com.example.resultReadSnapshotCoroutine]).
     */
    suspend fun listByAuthorizedListIds(
        ctx: DSLContext,
        authorizedListIds: List<UUID>,
        pageSize: Int,
        page: Long,
        completed: Boolean? = null,
    ): RepositoryResult<Page<Todo>> {
        if (authorizedListIds.isEmpty()) return Ok(PaginationUtil.emptyPage(pageSize, page))
        var conditions = TODO.TODO_LIST_ID.`in`(authorizedListIds)
        if (completed == true) {
            conditions = conditions.and(TODO.COMPLETED_AT.isNotNull)
        } else if (completed == false) {
            conditions = conditions.and(TODO.COMPLETED_AT.isNull)
        }
        return listPaged(ctx, conditions, pageSize, page)
    }

    private suspend fun listPaged(
        ctx: DSLContext,
        conditions: Condition,
        pageSize: Int,
        page: Long,
    ): RepositoryResult<Page<Todo>> = runWrappingError {
        val totalRows = ctx.selectCount()
            .from(TODO)
            .where(conditions)
            .awaitSingle()
            .get(0, Long::class.java)
        val totalPages = PaginationUtil.calculateTotalPages(totalRows, pageSize)

        // A page past the last has no rows: skip the query.
        val data = if (page > totalPages) {
            emptyList()
        } else {
            ctx.selectFrom(TODO)
                .where(conditions)
                // The id breaks ties: rows created in one transaction share a created_at.
                .orderBy(TODO.CREATED_AT.asc(), TODO.ID.asc())
                .limit(pageSize)
                .offset(PaginationUtil.calculateOffset(page, pageSize))
                .asFlow()
                .map(TodoMapper::toDomain)
                .toList()
        }

        Page(
            data = data,
            pageNumber = page,
            pageSize = pageSize,
            totalRows = totalRows,
            totalPages = totalPages,
        )
    }

    /**
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if no [Todo] was found.
     *
     * The `id` + `todo_list_id` match is a security-relevant invariant, not just a convenience filter:
     * authorization checks resolve a todo's permissions via its real parent list regardless of what
     * [todoListId] the caller supplies, so this compound match is what actually rejects a request that
     * targets a real, permitted todo through the wrong list segment in the URL. Do not drop it.
     */
    suspend fun getById(
        ctx: DSLContext,
        todoListId: UUID,
        id: UUID,
        lockRecords: Boolean = false,
        lockWait: Duration = RepositoryConsts.DEFAULT_LOCK_TIMEOUT,
    ): RepositoryResult<Todo> = runWrappingError {
        // TODO: Wait with R2DBC leads to failed queries, https://github.com/jOOQ/jOOQ/issues/19681
        //  Workaround is to set lock_timeout as a separate statement
        if (lockRecords) {
            ctx.setLocal("lock_timeout", DSL.inline(lockWait.toMillis().toString())).awaitFirstOrNull()
        }
        ctx.selectFrom(TODO)
            .where(TODO.ID.eq(id).and(TODO.TODO_LIST_ID.eq(todoListId)))
            .let { query ->
                if (lockRecords) {
                    query.forNoKeyUpdate()
                    // TODO: Wait with R2DBC leads to failed queries
                    //    .wait(lockWait.seconds.toInt())
                } else {
                    query
                }
            }
            .awaitFirstOrNull()
            ?.let(TodoMapper::toDomain)
    }.toNotFoundIfNull()

    /**
     * Inserts a new todo at version 1. An existing id is a
     * [com.example.core.repository.RepositoryError.RecordConstraintViolation], never an overwrite.
     */
    suspend fun insert(
        c: Configuration,
        todo: TodoForSave,
    ): RepositoryResult<Todo> = runWrappingError {
        c.dsl()
            .insertInto(TODO)
            .set(TodoMapper.toRecord(todo))
            .returning()
            .awaitSingle()
            .let(TodoMapper::toDomain)
    }

    /**
     * Persists what the domain saves ([TodoForSave], through the same mapper as [insert]) and increments the version.
     * Which fields may change is the domain's rule, not this query's. The write is guarded by [version], the version
     * the caller read under lock, so it can't overwrite a change it didn't see.
     *
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if the todo is gone or its version is no
     * longer [version]. See [getById] for the `id` + `todo_list_id` match.
     */
    suspend fun update(
        c: Configuration,
        todo: TodoForSave,
        version: Long,
    ): RepositoryResult<Todo> = runWrappingError {
        c.dsl()
            .update(TODO)
            .set(TodoMapper.toRecord(todo))
            .set(TODO.VERSION, TODO.VERSION + 1)
            .where(TODO.ID.eq(todo.id).and(TODO.TODO_LIST_ID.eq(todo.todoListId)).and(TODO.VERSION.eq(version)))
            .returning()
            .awaitFirstOrNull()
            ?.let(TodoMapper::toDomain)
    }.toNotFoundIfNull()

    /**
     * With a [version], deletes only if the todo is still at that version.
     *
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if nothing was deleted.
     *
     * See [getById] — the `id` + `todo_list_id` match here is the same security-relevant invariant,
     * not just a convenience filter.
     */
    suspend fun delete(
        c: Configuration,
        todoListId: UUID,
        id: UUID,
        version: Long? = null,
    ): RepositoryResult<Unit> = runWrappingError {
        c.dsl()
            .deleteFrom(TODO)
            .where(TODO.ID.eq(id).and(TODO.TODO_LIST_ID.eq(todoListId)))
            .and(version?.let(TODO.VERSION::eq) ?: DSL.noCondition())
            .awaitSingle()
    }.mapExpectingOne()

}
