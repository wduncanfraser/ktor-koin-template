package com.example.todo.repository.mappers

import com.example.generated.db.tables.records.TodoRecord
import com.example.todo.domain.Todo
import com.example.todo.domain.TodoForSave
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/**
 * Repository mappers are used to convert from our jOOQ models to Domain models, and vice versa.
 */
object TodoMapper {
    fun toDomain(record: TodoRecord) = Todo(
        id = checkNotNull(record.id) { "todo.id is null" },
        name = checkNotNull(record.name) { "todo.name is null" },
        completedAt = record.completedAt?.toKotlinInstant(),
        todoListId = checkNotNull(record.todoListId) { "todo.todo_list_id is null" },
        createdByUserId = checkNotNull(record.createdByUserId) { "todo.created_by_user_id is null" },
        createdAt = checkNotNull(record.createdAt) { "todo.created_at is null" }.toKotlinInstant(),
        updatedAt = checkNotNull(record.updatedAt) { "todo.updated_at is null" }.toKotlinInstant(),
        version = checkNotNull(record.version) { "todo.version is null" },
    )

    fun toRecord(todo: TodoForSave) = TodoRecord(
        id = todo.id,
        name = todo.name,
        completedAt = todo.completedAt?.toJavaInstant(),
        todoListId = todo.todoListId,
        createdByUserId = todo.createdByUserId,
    )
}
