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
        page: Int,
    ): RepositoryResult<Page<TodoList>> {
        if (authorizedIds.isEmpty()) return Ok(PaginationUtil.emptyPage(pageSize, page))
        return runWrappingError {
            val conditions = TODO_LIST.ID.`in`(authorizedIds)
            val totalRows = ctx.selectCount()
                .from(TODO_LIST)
                .where(conditions)
                .awaitSingle()
                .get(0, Int::class.java)
            val totalPages = PaginationUtil.calculateTotalPages(totalRows, pageSize)
            val offset = PaginationUtil.calculateOffset(page, pageSize)

            val data = ctx.selectFrom(TODO_LIST)
                .where(conditions)
                .orderBy(TODO_LIST.CREATED_AT.asc())
                .limit(pageSize)
                .offset(offset)
                .asFlow()
                .map(TodoListMapper::toDomain)
                .toList()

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
                    query.forUpdate()
                    // TODO: Wait with R2DBC leads to failed queries
                    //    .wait(lockWait.seconds.toInt())
                } else {
                    query
                }
            }
            .awaitFirstOrNull()
            ?.let(TodoListMapper::toDomain)
    }.toNotFoundIfNull()

    suspend fun upsert(
        c: Configuration,
        todoList: TodoListForSave,
    ): RepositoryResult<TodoList> = runWrappingError {
        val record = TodoListMapper.toRecord(todoList)
        val result = c.dsl()
            .insertInto(TODO_LIST)
            .set(record)
            .onDuplicateKeyUpdate()
            .set(record)
            .returning()
            .awaitSingle()
        TodoListMapper.toDomain(result)
    }

    /**
     * Cascade deletes all [com.example.todo.domain.Todo]s belonging to this list.
     *
     * Returns [com.example.core.repository.RepositoryError.RecordNotFound] if nothing was deleted.
     */
    suspend fun delete(
        c: Configuration,
        id: UUID,
    ): RepositoryResult<Unit> = runWrappingError {
        c.dsl()
            .deleteFrom(TODO_LIST)
            .where(TODO_LIST.ID.eq(id))
            .awaitSingle()
    }.mapExpectingOne()
}
