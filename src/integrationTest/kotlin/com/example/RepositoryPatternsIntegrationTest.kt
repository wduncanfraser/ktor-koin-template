package com.example

import com.example.core.repository.RepositoryError
import com.example.core.repository.runWrappingError
import com.example.todolist.domain.TodoListForSave
import com.example.todolist.repository.TodoListRepository
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactive.awaitFirstOrNull
import org.jooq.DSLContext
import org.koin.ktor.ext.get
import java.time.Duration
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

class RepositoryPatternsIntegrationTest : IntegrationTestBase({
    test("getById successfully acquires lock after previous transaction completes") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()

        ctx.resultTransactionCoroutine { c ->
            repository.insert(
                c = c,
                todoList = TodoListForSave(
                    id = id,
                    name = "Lock test",
                    description = null,
                    createdByUserId = "test-user",
                ),
            )
        }

        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()

        coroutineScope {
            val lockHolder = async {
                ctx.resultTransactionCoroutine { config ->
                    val result = repository.getById(config.dsl(), id, lockRecords = true)
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                    result
                }
            }

            lockAcquired.await()

            // Start the second transaction while the lock is still held — it will block at the DB
            val secondResult = async {
                ctx.resultTransactionCoroutine { config ->
                    repository.getById(config.dsl(), id, lockRecords = true)
                }
            }

            // Give the second transaction time to issue its SELECT FOR UPDATE before releasing
            delay(100.milliseconds)
            releaseLock.complete(Unit)
            lockHolder.await()

            secondResult.await().isOk shouldBe true
        }
    }

    test("getById returns UnhandledException on lock wait timeout") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()

        ctx.resultTransactionCoroutine { c ->
            repository.insert(
                c = c,
                todoList = TodoListForSave(
                    id = id,
                    name = "Lock test",
                    description = null,
                    createdByUserId = "test-user",
                ),
            )
        }

        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()

        coroutineScope {
            // Coroutine 1: hold a FOR UPDATE lock on the row
            val lockHolder = async {
                ctx.resultTransactionCoroutine { config ->
                    val result = repository.getById(config.dsl(), id, lockRecords = true)
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                    result
                }
            }

            // Wait until the lock is confirmed to be held
            lockAcquired.await()

            // Coroutine 2: attempt to acquire the same lock with a short timeout
            val result = ctx.resultTransactionCoroutine { config ->
                repository.getById(
                    ctx = config.dsl(),
                    id = id,
                    lockRecords = true,
                    lockWait = Duration.ofMillis(100),
                )
            }

            releaseLock.complete(Unit)
            lockHolder.await()

            result.isErr shouldBe true
            result.getError().shouldBeInstanceOf<RepositoryError.LockTimeout>()
        }
    }

    test("getById's lock doesn't wait on a todo being created in the list") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val id = UUID.randomUUID()
        repository.insert(
            ctx.configuration(),
            TodoListForSave(id = id, name = "Lock test", description = null, createdByUserId = "test-user"),
        ).isOk shouldBe true

        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()

        coroutineScope {
            // A todo insert's foreign key check takes FOR KEY SHARE on its list, and holds it until it commits.
            val creating = async {
                ctx.resultTransactionCoroutine { config ->
                    val result = runWrappingError {
                        config.dsl().resultQuery("SELECT 1 FROM todo_list WHERE id = {0} FOR KEY SHARE", id)
                            .awaitFirstOrNull()
                    }
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                    result
                }
            }
            lockAcquired.await()

            val result = ctx.resultTransactionCoroutine { config ->
                repository.getById(config.dsl(), id, lockRecords = true, lockWait = Duration.ofMillis(100))
            }

            releaseLock.complete(Unit)
            creating.await()
            result.isOk shouldBe true
        }
    }

    test("insert never overwrites: an existing id is a constraint violation") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val list = TodoListForSave(id = UUID.randomUUID(), name = "First", description = null, createdByUserId = "a")

        repository.insert(ctx.configuration(), list).isOk shouldBe true
        val again = repository.insert(ctx.configuration(), list.copy(name = "Second", createdByUserId = "b"))

        again.getError().shouldBeInstanceOf<RepositoryError.RecordConstraintViolation>()
        repository.getById(ctx, list.id).get()?.name shouldBe "First"
    }

    test("update increments the version, and is guarded by the version read") {
        val ctx = application.get<DSLContext>()
        val repository = application.get<TodoListRepository>()
        val list = TodoListForSave(id = UUID.randomUUID(), name = "First", description = null, createdByUserId = "a")
        repository.insert(ctx.configuration(), list).get()?.version shouldBe 1

        val updated = repository.update(ctx.configuration(), list.copy(name = "Second"), version = 1)
        updated.get()?.version shouldBe 2

        val stale = repository.update(ctx.configuration(), list.copy(name = "Third"), version = 1)
        stale.getError() shouldBe RepositoryError.RecordNotFound
        repository.getById(ctx, list.id).get()?.name shouldBe "Second"
    }
})
