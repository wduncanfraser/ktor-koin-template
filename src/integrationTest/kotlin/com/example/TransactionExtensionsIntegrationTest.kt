package com.example

import com.example.core.repository.RepositoryError
import com.example.todolist.domain.TodoListForSave
import com.example.todolist.repository.TodoListRepository
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.koin.ktor.ext.get
import java.util.UUID

class TransactionExtensionsIntegrationTest : IntegrationTestBase({
    test("resultTransactionCoroutine rolls back inserts when Err is returned") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()

        val result = ctx.resultTransactionCoroutine { c ->
            repository.insert(
                c = c,
                todoList = TodoListForSave(
                    id = id,
                    name = "Rollback test",
                    description = null,
                    createdByUserId = "test-user",
                ),
            )
            Err(RepositoryError.RecordNotFound)
        }

        result shouldBe Err(RepositoryError.RecordNotFound)

        val afterRollback = repository.getById(ctx, id)
        afterRollback shouldBe Err(RepositoryError.RecordNotFound)
    }

    test("resultTransactionCoroutine rolls back inserts when an exception is thrown") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()

        shouldThrow<RuntimeException> {
            ctx.resultTransactionCoroutine { c ->
                repository.insert(
                    c,
                    TodoListForSave(id = id, name = "Rollback test", description = null, createdByUserId = "test-user"),
                )
                throw RuntimeException("Simulated failure")
            }
        }

        val afterRollback = repository.getById(ctx, id)
        afterRollback shouldBe Err(RepositoryError.RecordNotFound)
    }

    test("resultTransactionCoroutine commits inserts when Ok is returned") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()

        val result = ctx.resultTransactionCoroutine { c ->
            repository.insert(
                c = c,
                todoList = TodoListForSave(
                    id = id,
                    name = "Commit test",
                    description = null,
                    createdByUserId = "test-user",
                ),
            )
        }

        result.isOk shouldBe true

        val afterCommit = repository.getById(ctx, id)
        afterCommit.isOk shouldBe true
    }

    test("resultReadSnapshotCoroutine gives the count and page one snapshot") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        fun list(id: UUID, name: String) =
            TodoListForSave(id = id, name = name, description = null, createdByUserId = "test-user")
        val existing = UUID.randomUUID()
        val later = UUID.randomUUID()
        repository.insert(ctx.configuration(), list(existing, "existing")).isOk shouldBe true
        val ids = listOf(existing, later)

        val result = ctx.resultReadSnapshotCoroutine { c ->
            val before = repository.list(c.dsl(), ids, pageSize = 20, page = 1).get().shouldNotBeNull()
            // Committed by another connection between the two listings.
            repository.insert(ctx.configuration(), list(later, "later")).isOk shouldBe true
            val after = repository.list(c.dsl(), ids, pageSize = 20, page = 1).get().shouldNotBeNull()
            Ok(Triple(before.totalRows, after.totalRows, after.data.size))
        }

        result shouldBe Ok(Triple(1L, 1L, 1))
    }

    test("resultReadSnapshotCoroutine can't write") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()
        val list = TodoListForSave(id = id, name = "Read-only", description = null, createdByUserId = "test-user")

        ctx.resultReadSnapshotCoroutine { c -> repository.insert(c, list) }.isErr shouldBe true
        repository.getById(ctx, id) shouldBe Err(RepositoryError.RecordNotFound)
    }
})
