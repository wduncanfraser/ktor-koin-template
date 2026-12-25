package com.example.todolist.repository

import com.example.core.domain.Page
import com.example.core.repository.RepositoryConsts
import com.example.core.repository.RepositoryResult
import com.example.core.repository.PaginationUtil
import com.example.core.repository.mapExpectingOne
import com.example.core.repository.runWrappingError
import com.example.core.repository.toNotFoundIfNull
import com.example.generated.db.tables.references.TODO_LIST
import com.example.todolist.domain.TodoList
import com.example.todolist.domain.TodoListForSave
import com.example.todolist.repository.mappers.TodoListMapper
import com.github.michaelbull.result.Ok
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Duration
import java.util.UUID

class TodoListRepository {
    /**
     * Must run in a REPEATABLE READ transaction so the count and page come from one snapshot
     * (services use [com.example.resultReadSnapshotCoroutine]).
     */
    suspend fun list(
        ctx: DSLContext,
        authorizedIds: List<UUID>,
        pageSize: Int,
        page: Long,
    ): RepositoryResult<Page<TodoList>> {
        if (authorizedIds.isEmpty()) return Ok(PaginationUtil.emptyPage(pageSize, page))
        return runWrappingError {
            val conditions = TODO_LIST.ID.`in`(authorizedIds)
            val totalRows = ctx.selectCount()
                .from(TODO_LIST)
                .where(conditions)
                .awaitSingle()
                .get(0, Long::class.java)
            val totalPages = PaginationUtil.calculateTotalPages(totalRows, pageSize)

            // A page past the last has no rows: skip the query.
            val data = if (page > totalPages) {
                emptyList()
            } else {
                ctx.selectFrom(TODO_LIST)
                    .where(conditions)
                    // The id breaks ties: rows created in one transaction share a created_at.
                    .orderBy(TODO_LIST.CREATED_AT.asc(), TODO_LIST.ID.asc())
                    .limit(pageSize)
                    .offset(PaginationUtil.calculateOffset(page, pageSize))
                    .asFlow()
                    .map(TodoListMapper::toDomain)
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
    }

    /**
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if no [TodoList] was found.
     */
    suspend fun getById(
        ctx: DSLContext,
        id: UUID,
        lockRecords: Boolean = false,
        lockWait: Duration = RepositoryConsts.DEFAULT_LOCK_TIMEOUT,
    ): RepositoryResult<TodoList> = runWrappingError {
        // TODO: Wait with R2DBC leads to failed queries, https://github.com/jOOQ/jOOQ/issues/19681
        //  Workaround is to set lock_timeout as a separate statement
        if (lockRecords) {
            ctx.setLocal("lock_timeout", DSL.inline(lockWait.toMillis().toString())).awaitFirstOrNull()
        }
        ctx.selectFrom(TODO_LIST)
            .where(TODO_LIST.ID.eq(id))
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
            ?.let(TodoListMapper::toDomain)
    }.toNotFoundIfNull()

    /**
     * Inserts a new list at version 1. An existing id is a
     * [com.example.core.repository.RepositoryError.RecordConstraintViolation], never an overwrite.
     */
    suspend fun insert(
        c: Configuration,
        todoList: TodoListForSave,
    ): RepositoryResult<TodoList> = runWrappingError {
        c.dsl()
            .insertInto(TODO_LIST)
            .set(TodoListMapper.toRecord(todoList))
            .returning()
            .awaitSingle()
            .let(TodoListMapper::toDomain)
    }

    /**
     * Persists what the domain saves ([TodoListForSave], through the same mapper as [insert]) and increments the
     * version. Which fields may change is the domain's rule, not this query's. The write is guarded by [version], the
     * version the caller read under lock, so it can't overwrite a change it didn't see.
     *
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if the list is gone or its version is no
     * longer [version].
     */
    suspend fun update(
        c: Configuration,
        todoList: TodoListForSave,
        version: Long,
    ): RepositoryResult<TodoList> = runWrappingError {
        c.dsl()
            .update(TODO_LIST)
            .set(TodoListMapper.toRecord(todoList))
            .set(TODO_LIST.VERSION, TODO_LIST.VERSION + 1)
            .where(TODO_LIST.ID.eq(todoList.id).and(TODO_LIST.VERSION.eq(version)))
            .returning()
            .awaitFirstOrNull()
            ?.let(TodoListMapper::toDomain)
    }.toNotFoundIfNull()

    /**
     * Cascade deletes all [com.example.todo.domain.Todo]s belonging to this list. With a [version], deletes only if
     * the list is still at that version.
     *
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if nothing was deleted.
     */
    suspend fun delete(
        c: Configuration,
        id: UUID,
        version: Long? = null,
    ): RepositoryResult<Unit> = runWrappingError {
        c.dsl()
            .deleteFrom(TODO_LIST)
            .where(TODO_LIST.ID.eq(id))
            .and(version?.let(TODO_LIST.VERSION::eq) ?: DSL.noCondition())
            .awaitSingle()
    }.mapExpectingOne()
}
