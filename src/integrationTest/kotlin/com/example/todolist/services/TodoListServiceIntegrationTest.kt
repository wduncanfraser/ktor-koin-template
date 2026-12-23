package com.example.todolist.services

import com.example.IntegrationTestBase
import com.example.core.authorization.AuthorizationError
import com.example.core.authorization.AuthorizationService
import com.example.core.authorization.AuthorizationTuple
import com.example.core.idempotency.Idempotency
import com.example.core.jobs.JobQueue
import com.example.generated.db.tables.references.TODO_LIST
import com.example.todolist.domain.TodoListForCreate
import com.example.todolist.repository.TodoListRepository
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.DSLContext
import org.koin.ktor.ext.get

/** Writes no tuples, as if OpenFGA were unavailable; everything else goes to [delegate]. */
private class FailingWrites(delegate: AuthorizationService) : AuthorizationService by delegate {
    override suspend fun writeTuples(tuples: List<AuthorizationTuple>): Result<Unit, AuthorizationError> =
        Err(AuthorizationError.WriteFailed(IllegalStateException("OpenFGA unavailable")))
}

class TodoListServiceIntegrationTest : IntegrationTestBase({
    test("createTodoList rolls the list back when its owner tuple can't be written") {
        val ctx = application.get<DSLContext>()
        val service = TodoListService(
            ctx,
            application.get<TodoListRepository>(),
            FailingWrites(application.get<AuthorizationService>()),
            application.get<JobQueue>(),
            application.get<Idempotency>(),
        )

        val error = service.createTodoList("test-user-id", TodoListForCreate(name = "Orphan", description = null))
            .getError()

        error.shouldBeInstanceOf<TodoListServiceError.UnhandledServiceError>()
        ctx.selectCount().from(TODO_LIST).awaitSingle().value1() shouldBe 0
    }
})
