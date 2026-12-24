package com.example.todolist.api

import com.example.IntegrationTestBase
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.headerError
import com.example.core.authorization.AuthorizationResource
import com.example.core.authorization.AuthorizationService
import com.example.core.authorization.AuthorizationTuple
import com.example.core.authorization.DeleteTuplesJobHandler
import com.example.core.validation.ErrorCode
import com.example.generated.api.models.CreateTodoListRequestContract
import com.example.generated.api.models.CreateTodoRequestContract
import com.example.generated.api.models.ProblemDetailsContract
import com.example.generated.api.models.TodoListResponseContract
import com.example.generated.api.models.TodoResponseContract
import com.example.generated.api.models.UpdateTodoListRequestContract
import com.example.generated.api.models.UpdateTodoRequestContract
import com.example.todolist.api.TodoListControllerIntegrationTest.Companion.todoItemUrl
import com.example.todolist.api.TodoListControllerIntegrationTest.Companion.todoListUrl
import com.example.todolist.api.TodoListControllerIntegrationTest.Companion.todoListsUrl
import com.example.todolist.api.TodoListControllerIntegrationTest.Companion.todoUrl
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.koin.ktor.ext.get
import java.util.UUID

class ConditionalRequestsIntegrationTest : IntegrationTestBase({
    context("todo lists") {
        test("a create, a read and each update carry the version and its ETag") {
            val client = createAuthenticatedTestClient()

            val created = client.createList()
            created.status shouldBe HttpStatusCode.Created
            created.headers[HttpHeaders.ETag] shouldBe "\"1\""
            val list = created.body<TodoListResponseContract>()
            list.version shouldBe 1

            client.get(todoListUrl(list.id)).headers[HttpHeaders.ETag] shouldBe "\"1\""

            val updated = client.updateList(list.id, "Renamed")
            updated.status shouldBe HttpStatusCode.OK
            updated.headers[HttpHeaders.ETag] shouldBe "\"2\""
            updated.body<TodoListResponseContract>().version shouldBe 2
            client.get(todoListUrl(list.id)).headers[HttpHeaders.ETag] shouldBe "\"2\""
        }

        listOf("\"1\"", "*", """"7", "1"""").forEach { ifMatch ->
            test("an update with If-Match $ifMatch matching the current version applies") {
                val client = createAuthenticatedTestClient()
                val list = client.createList().body<TodoListResponseContract>()

                val response = client.updateList(list.id, "Renamed", ifMatch)

                response.status shouldBe HttpStatusCode.OK
                response.body<TodoListResponseContract>().name shouldBe "Renamed"
            }
        }

        listOf("\"2\"", "W/\"1\"").forEach { ifMatch ->
            test("an update with If-Match $ifMatch is a 412 and changes nothing") {
                val client = createAuthenticatedTestClient()
                val list = client.createList().body<TodoListResponseContract>()

                client.updateList(list.id, "Renamed", ifMatch).shouldBePreconditionFailed()

                val current = client.get(todoListUrl(list.id)).body<TodoListResponseContract>()
                current.name shouldBe "Original"
                current.version shouldBe 1
            }
        }

        test("an update with a stale ETag is a 412") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()
            client.updateList(list.id, "First", "\"1\"").status shouldBe HttpStatusCode.OK

            client.updateList(list.id, "Second", "\"1\"").shouldBePreconditionFailed()
            client.get(todoListUrl(list.id)).body<TodoListResponseContract>().name shouldBe "First"
        }

        test("a malformed If-Match is a 400 naming the header") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()

            val response = client.updateList(list.id, "Renamed", "1")

            response.status shouldBe HttpStatusCode.BadRequest
            response.body<ProblemDetailsContract>().errors shouldBe
                listOf(headerError(HttpHeaders.IfMatch, ErrorCode.INVALID_FORMAT))
        }

        test("of two concurrent updates with the same ETag, one applies and the other is a 412") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()

            val statuses = coroutineScope {
                listOf("A", "B").map { name -> async { client.updateList(list.id, name, "\"1\"").status } }
                    .awaitAll()
            }

            statuses shouldContainExactlyInAnyOrder listOf(HttpStatusCode.OK, HttpStatusCode.PreconditionFailed)
            client.get(todoListUrl(list.id)).body<TodoListResponseContract>().version shouldBe 2
        }

        test("a delete with a stale ETag is a 412 and keeps the list; with the current one it deletes") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()
            client.updateList(list.id, "Renamed").status shouldBe HttpStatusCode.OK

            client.delete(todoListUrl(list.id)) { header(HttpHeaders.IfMatch, "\"1\"") }.shouldBePreconditionFailed()
            client.get(todoListUrl(list.id)).status shouldBe HttpStatusCode.OK
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 0

            client.delete(todoListUrl(list.id)) { header(HttpHeaders.IfMatch, "\"2\"") }.status shouldBe
                HttpStatusCode.NoContent
            client.get(todoListUrl(list.id)).status shouldBe HttpStatusCode.NotFound
        }

        test("a delete with If-Match of a missing list is a 404") {
            val client = createAuthenticatedTestClient()

            client.delete(todoListUrl(UUID.randomUUID())) { header(HttpHeaders.IfMatch, "*") }.status shouldBe
                HttpStatusCode.NotFound
        }

        test("a caller who can't write gets a 403 or 404, not a 412, whatever the If-Match") {
            val owner = createAuthenticatedTestClient()
            val other = createAuthenticatedTestClient(secondTestSession())
            val list = owner.createList().body<TodoListResponseContract>()

            other.updateList(list.id, "Renamed", "\"9\"").status shouldBe HttpStatusCode.NotFound

            application.get<AuthorizationService>().writeTuples(listOf(
                AuthorizationTuple.UserRelation(
                    "test-user-id-2", "viewer", AuthorizationResource.TodoList(UUID.fromString(list.id)),
                ),
            ))
            other.updateList(list.id, "Renamed", "\"9\"").status shouldBe HttpStatusCode.Forbidden
            other.delete(todoListUrl(list.id)) { header(HttpHeaders.IfMatch, "\"9\"") }.status shouldBe
                HttpStatusCode.Forbidden
        }

        test("an idempotent replay of a create carries the ETag of the stored body") {
            val client = createAuthenticatedTestClient()
            val first = client.createList(idempotencyKey = "key-1")
            val list = first.body<TodoListResponseContract>()
            client.updateList(list.id, "Renamed").status shouldBe HttpStatusCode.OK

            val replay = client.createList(idempotencyKey = "key-1")

            replay.status shouldBe HttpStatusCode.Created
            replay.headers[HttpHeaders.ETag] shouldBe "\"1\""
            first.headers[HttpHeaders.ETag] shouldBe "\"1\""
        }
    }

    context("todos") {
        test("a create, a read and each update carry the version and its ETag; the list's version is unchanged") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()

            val created = client.createTodo(list.id)
            created.status shouldBe HttpStatusCode.Created
            created.headers[HttpHeaders.ETag] shouldBe "\"1\""
            val todo = created.body<TodoResponseContract>()
            todo.version shouldBe 1
            client.get(todoItemUrl(list.id, todo.id)).headers[HttpHeaders.ETag] shouldBe "\"1\""

            val updated = client.updateTodo(list.id, todo.id, completed = true, ifMatch = "\"1\"")
            updated.status shouldBe HttpStatusCode.OK
            updated.headers[HttpHeaders.ETag] shouldBe "\"2\""
            updated.body<TodoResponseContract>().version shouldBe 2

            client.get(todoListUrl(list.id)).body<TodoListResponseContract>().version shouldBe 1
        }

        test("an update keeps an existing completed date, a domain rule") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()
            val todo = client.createTodo(list.id).body<TodoResponseContract>()
            val completed = client.updateTodo(list.id, todo.id, completed = true).body<TodoResponseContract>()

            val again = client.updateTodo(list.id, todo.id, completed = true, ifMatch = "\"2\"")

            again.status shouldBe HttpStatusCode.OK
            assertSoftly(again.body<TodoResponseContract>()) {
                completedAt shouldBe completed.completedAt
                version shouldBe 3
            }
        }

        test("an update with a stale ETag is a 412 and changes nothing") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()
            val todo = client.createTodo(list.id).body<TodoResponseContract>()
            client.updateTodo(list.id, todo.id, completed = true).status shouldBe HttpStatusCode.OK

            client.updateTodo(list.id, todo.id, completed = false, ifMatch = "\"1\"").shouldBePreconditionFailed()

            val current = client.get(todoItemUrl(list.id, todo.id)).body<TodoResponseContract>()
            current.completed shouldBe true
            current.version shouldBe 2
        }

        test("a delete with a stale ETag is a 412 and keeps the todo; with the current one it deletes") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()
            val todo = client.createTodo(list.id).body<TodoResponseContract>()
            client.updateTodo(list.id, todo.id, completed = true).status shouldBe HttpStatusCode.OK

            client.delete(todoItemUrl(list.id, todo.id)) { header(HttpHeaders.IfMatch, "\"1\"") }
                .shouldBePreconditionFailed()
            client.get(todoItemUrl(list.id, todo.id)).status shouldBe HttpStatusCode.OK

            client.delete(todoItemUrl(list.id, todo.id)) { header(HttpHeaders.IfMatch, "\"2\"") }.status shouldBe
                HttpStatusCode.NoContent
            client.get(todoItemUrl(list.id, todo.id)).status shouldBe HttpStatusCode.NotFound
        }

        test("an idempotent replay of a create carries the ETag of the stored body") {
            val client = createAuthenticatedTestClient()
            val list = client.createList().body<TodoListResponseContract>()
            client.createTodo(list.id, idempotencyKey = "key-1").status shouldBe HttpStatusCode.Created

            val replay = client.createTodo(list.id, idempotencyKey = "key-1")

            replay.status shouldBe HttpStatusCode.Created
            replay.headers[HttpHeaders.ETag] shouldBe "\"1\""
        }
    }
})

private suspend fun HttpClient.createList(idempotencyKey: String? = null): HttpResponse = post(todoListsUrl()) {
    idempotencyKey?.let { header("Idempotency-Key", it) }
    contentType(ContentType.Application.Json)
    setBody(CreateTodoListRequestContract(name = "Original"))
}

private suspend fun HttpClient.updateList(id: String, name: String, ifMatch: String? = null): HttpResponse =
    put(todoListUrl(id)) {
        ifMatch?.let { header(HttpHeaders.IfMatch, it) }
        contentType(ContentType.Application.Json)
        setBody(UpdateTodoListRequestContract(name = name))
    }

private suspend fun HttpClient.createTodo(listId: String, idempotencyKey: String? = null): HttpResponse =
    post(todoUrl(listId)) {
        idempotencyKey?.let { header("Idempotency-Key", it) }
        contentType(ContentType.Application.Json)
        setBody(CreateTodoRequestContract(name = "Todo"))
    }

private suspend fun HttpClient.updateTodo(
    listId: String,
    todoId: String,
    completed: Boolean,
    ifMatch: String? = null,
): HttpResponse = put(todoItemUrl(listId, todoId)) {
    ifMatch?.let { header(HttpHeaders.IfMatch, it) }
    contentType(ContentType.Application.Json)
    setBody(UpdateTodoRequestContract(name = "Todo", completed = completed))
}

private suspend fun HttpResponse.shouldBePreconditionFailed() {
    status shouldBe HttpStatusCode.PreconditionFailed
    assertSoftly(body<ProblemDetailsContract>()) {
        type shouldBe ProblemDetailsDefaults.PreconditionFailed.TYPE
        title shouldBe "Precondition Failed"
        detail shouldBe ProblemDetailsDefaults.PreconditionFailed.MESSAGE
        errors shouldBe null
    }
}
