package com.example.todolist.repository.mappers

import com.example.generated.db.tables.records.TodoListRecord
import com.example.todolist.domain.TodoList
import com.example.todolist.domain.TodoListForSave
import kotlin.time.toKotlinInstant

/**
 * Repository mappers are used to convert from our jOOQ models to Domain models, and vice versa.
 */
object TodoListMapper {
    fun toDomain(record: TodoListRecord) = TodoList(
        id = checkNotNull(record.id) { "todo_list.id is null" },
        name = checkNotNull(record.name) { "todo_list.name is null" },
        description = record.description,
        createdByUserId = checkNotNull(record.createdByUserId) { "todo_list.created_by_user_id is null" },
        createdAt = checkNotNull(record.createdAt) { "todo_list.created_at is null" }.toKotlinInstant(),
        updatedAt = checkNotNull(record.updatedAt) { "todo_list.updated_at is null" }.toKotlinInstant(),
        version = checkNotNull(record.version) { "todo_list.version is null" },
    )

    fun toRecord(todoList: TodoListForSave) = TodoListRecord(
        id = todoList.id,
        name = todoList.name,
        description = todoList.description,
        createdByUserId = todoList.createdByUserId,
    )
}
