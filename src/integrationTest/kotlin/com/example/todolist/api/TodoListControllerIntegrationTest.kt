package com.example.todolist.api

import com.example.IntegrationTestBase
import com.example.TEST_MAX_BODY_BYTES
import com.example.core.api.bodyError
import com.example.core.api.parameterError
import com.example.core.validation.ErrorCode
import com.example.generated.api.models.ErrorItemContract
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.authorization.AuthorizationResource
import com.example.core.authorization.AuthorizationService
import com.example.core.authorization.DeleteTuplesJobHandler
import com.example.core.authorization.AuthorizationTuple
import com.example.core.validation.ITEM_NAME_MAX_LENGTH
import com.example.generated.api.models.CreateTodoListRequestContract
import com.example.generated.api.models.CreateTodoRequestContract
import com.example.generated.api.models.ListTodoListsResponseContract
import com.example.generated.api.models.ListTodosResponseContract
import com.example.generated.api.models.ProblemDetailsContract
import com.example.generated.api.models.TodoListResponseContract
import com.example.generated.api.models.TodoResponseContract
import com.example.generated.api.models.UpdateTodoListRequestContract
import com.example.generated.api.models.UpdateTodoRequestContract
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import org.koin.ktor.ext.get
import org.jooq.DSLContext
import kotlinx.coroutines.reactive.awaitSingle
import com.example.generated.db.tables.references.TODO_LIST
import java.time.Instant
import java.util.UUID

class TodoListControllerIntegrationTest : IntegrationTestBase({
    context("POST /api/v1/todo-lists") {
        test("creates a todo list") {
            val client = createAuthenticatedTestClient()

            val response = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }

            response.status shouldBe HttpStatusCode.Created
            val list = response.body<TodoListResponseContract>()
            assertSoftly(list) {
                name shouldBe "My List"
                description shouldBe null
                createdBy shouldBe "test-user-id"
                id shouldNotBe null
                createdAt shouldNotBe null
                updatedAt shouldNotBe null
            }
        }

        test("creates a todo list with description") {
            val client = createAuthenticatedTestClient()

            val response = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List", description = "A description"))
            }

            response.status shouldBe HttpStatusCode.Created
            val list = response.body<TodoListResponseContract>()
            list.description shouldBe "A description"
        }

        listOf(
            """{"description":"no name"}""" to bodyError("/name", ErrorCode.FIELD_REQUIRED),
            """{"name":5}""" to bodyError("/name", ErrorCode.INVALID_FORMAT),
            """{"name":null}""" to bodyError("/name", ErrorCode.INVALID_FORMAT),
            """{"name":""" to bodyError("", ErrorCode.REQUEST_DESERIALIZATION_ERROR),
            """[]""" to bodyError("", ErrorCode.INVALID_FORMAT),
            """{"name":""}""" to bodyError("/name", ErrorCode.INVALID_SIZE),
            """{"name":"${"x".repeat(ITEM_NAME_MAX_LENGTH + 1)}"}""" to bodyError("/name", ErrorCode.INVALID_SIZE),
            """{"name":"a","description":""}""" to bodyError("/description", ErrorCode.INVALID_SIZE),
        ).forEach { (body, error) ->
            test("returns 400 naming the field for ${body.take(BODY_LABEL_LENGTH)}") {
                val client = createAuthenticatedTestClient()

                val response = client.post(todoListsUrl()) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }

                response.shouldBeContractViolation(error)
            }
        }

        test("returns 415 for a body that isn't JSON") {
            val client = createAuthenticatedTestClient()
            val body = """{"name":"My List"}""".toByteArray()

            for (contentType in listOf(ContentType.Text.Plain, null)) {
                val response = client.post(todoListsUrl()) {
                    setBody(ByteArrayContent(body, contentType))
                }

                response.status shouldBe HttpStatusCode.UnsupportedMediaType
                response.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                val problem = response.body<ProblemDetailsContract>()
                assertSoftly(problem) {
                    type shouldBe ProblemDetailsDefaults.BadRequest.TYPE
                    status shouldBe HttpStatusCode.UnsupportedMediaType.value
                    detail shouldBe ProblemDetailsDefaults.UnsupportedMediaType.MESSAGE
                }
            }
        }

        test("returns 413 for a body over the limit, whether or not it declares its length") {
            val client = createAuthenticatedTestClient()
            val body = """{"name":"${"a".repeat(TEST_MAX_BODY_BYTES.toInt())}"}""".toByteArray()
            val declared = ByteArrayContent(body, ContentType.Application.Json)
            val undeclared = object : OutgoingContent.WriteChannelContent() {
                override val contentType = ContentType.Application.Json
                override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeFully(body)
            }

            for (content in listOf(declared, undeclared)) {
                val response = client.post(todoListsUrl()) { setBody(content) }

                response.status shouldBe HttpStatusCode.PayloadTooLarge
                val problem = response.body<ProblemDetailsContract>()
                assertSoftly(problem) {
                    type shouldBe ProblemDetailsDefaults.BadRequest.TYPE
                    detail shouldBe ProblemDetailsDefaults.PayloadTooLarge.MESSAGE
                }
            }
        }

        test("accepts members the contract doesn't define") {
            val client = createAuthenticatedTestClient()

            val response = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"My List","color":"blue"}""")
            }

            response.status shouldBe HttpStatusCode.Created
        }

        test("counts the name's length in characters, not UTF-16 units") {
            val client = createAuthenticatedTestClient()
            val emoji = "\uD83D\uDE00"

            val response = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = emoji.repeat(ITEM_NAME_MAX_LENGTH)))
            }

            response.status shouldBe HttpStatusCode.Created
            response.body<TodoListResponseContract>().name shouldBe emoji.repeat(ITEM_NAME_MAX_LENGTH)

            client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = emoji.repeat(ITEM_NAME_MAX_LENGTH + 1)))
            }.shouldBeContractViolation(bodyError("/name", ErrorCode.INVALID_SIZE))
        }

        test("returns 401 without a session cookie") {
            val client = createTestClient { followRedirects = false }

            val response = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }

            response.status shouldBe HttpStatusCode.Unauthorized
        }
    }

    context("GET /api/v1/todo-lists") {
        test("returns empty list when no todo lists exist") {
            val client = createAuthenticatedTestClient()

            val response = client.get(todoListsUrl())

            response.status shouldBe HttpStatusCode.OK
            val body = response.body<ListTodoListsResponseContract>()
            body.data shouldHaveSize 0
        }

        test("returns previously created todo lists") {
            val client = createAuthenticatedTestClient()

            client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "First"))
            }
            client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Second"))
            }

            val response = client.get(todoListsUrl())

            response.status shouldBe HttpStatusCode.OK
            val body = response.body<ListTodoListsResponseContract>()
            body.data shouldHaveSize 2
        }

        test("pageSize=1 returns one item with correct pagination metadata") {
            val client = createAuthenticatedTestClient()

            repeat(3) { i ->
                client.post(todoListsUrl()) {
                    contentType(ContentType.Application.Json)
                    setBody(CreateTodoListRequestContract(name = "List $i"))
                }
            }

            val response = client.get(todoListsUrl()) {
                parameter("pageSize", "1")
                parameter("page", "1")
            }

            response.status shouldBe HttpStatusCode.OK
            val body = response.body<ListTodoListsResponseContract>()
            assertSoftly(body) {
                data shouldHaveSize 1
                pagination.pageSize shouldBe 1
                pagination.page shouldBe 1
                pagination.totalRows shouldBe 3
                pagination.totalPages shouldBe 3
            }
        }

        test("lists sharing a created_at page in id order, with no repeats or gaps") {
            val client = createAuthenticatedTestClient()
            repeat(5) { i ->
                client.post(todoListsUrl()) {
                    contentType(ContentType.Application.Json)
                    setBody(CreateTodoListRequestContract(name = "List $i"))
                }
            }
            // As if they were created in one transaction.
            application.get<DSLContext>().update(TODO_LIST)
                .set(TODO_LIST.CREATED_AT, Instant.parse("2026-01-01T00:00:00Z"))
                .awaitSingle()

            val paged = (1..3).flatMap { page ->
                client.get(todoListsUrl()) {
                    parameter("pageSize", "2")
                    parameter("page", "$page")
                }.body<ListTodoListsResponseContract>().data.map { it.id.toString() }
            }

            // Postgres orders uuids by their bytes, the same as their lowercase hex.
            paged shouldBe paged.sorted()
            paged.toSet() shouldHaveSize 5
        }

        test("a page past the last is empty, however large") {
            val client = createAuthenticatedTestClient()
            client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Only"))
            }

            val response = client.get(todoListsUrl()) { parameter("page", "${Int.MAX_VALUE}") }

            response.status shouldBe HttpStatusCode.OK
            assertSoftly(response.body<ListTodoListsResponseContract>()) {
                data.shouldBeEmpty()
                pagination.totalRows shouldBe 1
                pagination.totalPages shouldBe 1
            }
        }

        listOf(
            Triple("pageSize", "0", ErrorCode.VALUE_TOO_SMALL),
            Triple("pageSize", "101", ErrorCode.VALUE_TOO_LARGE),
            Triple("page", "0", ErrorCode.VALUE_TOO_SMALL),
            Triple("pageSize", "abc", ErrorCode.INVALID_FORMAT),
        ).forEach { (name, value, code) ->
            test("returns 400 naming $name for $name=$value") {
                val client = createAuthenticatedTestClient()

                val response = client.get(todoListsUrl()) { parameter(name, value) }

                response.shouldBeContractViolation(parameterError(name, code))
            }
        }
    }

    context("GET /api/v1/todo-lists/{list-id}") {
        test("returns a todo list by id") {
            val client = createAuthenticatedTestClient()

            val created = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val response = client.get(todoListUrl(created.id))

            response.status shouldBe HttpStatusCode.OK
            val list = response.body<TodoListResponseContract>()
            assertSoftly(list) {
                id shouldBe created.id
                name shouldBe "My List"
            }
        }

        test("returns 404 when todo list does not exist") {
            val client = createAuthenticatedTestClient()

            val response = client.get(todoListUrl(UUID.randomUUID()))

            response.status shouldBe HttpStatusCode.NotFound
            val problem = response.body<ProblemDetailsContract>()
            assertSoftly(problem) {
                type shouldBe "https://example.com/errors/not-found"
                status shouldBe HttpStatusCode.NotFound.value
            }
        }

        test("accepts a hyphenated id in any case, and 404s any other form") {
            val client = createAuthenticatedTestClient()
            val id = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Ids"))
            }.body<TodoListResponseContract>().id

            client.get(todoListUrl(id.uppercase())).status shouldBe HttpStatusCode.OK
            listOf("not-a-uuid", id.replace("-", ""), "{$id}", "urn:uuid:$id").forEach { other ->
                val listResponse = client.get(todoListUrl(other))
                listResponse.status shouldBe HttpStatusCode.NotFound
                listResponse.body<ProblemDetailsContract>().type shouldBe ProblemDetailsDefaults.NotFound.TYPE
                client.get(todoItemUrl(id, other)).status shouldBe HttpStatusCode.NotFound
            }
        }

        test("returns 404 for another user's todo list") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())

            val created = clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A list"))
            }.body<TodoListResponseContract>()

            val response = clientB.get(todoListUrl(created.id))

            response.status shouldBe HttpStatusCode.NotFound
        }
    }

    context("PUT /api/v1/todo-lists/{list-id}") {
        test("updates name") {
            val client = createAuthenticatedTestClient()

            val created = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Original"))
            }.body<TodoListResponseContract>()

            val response = client.put(todoListUrl(created.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoListRequestContract(name = "Updated"))
            }

            response.status shouldBe HttpStatusCode.OK
            val updated = response.body<TodoListResponseContract>()
            assertSoftly(updated) {
                id shouldBe created.id
                name shouldBe "Updated"
            }
        }

        test("clears description when set to null") {
            val client = createAuthenticatedTestClient()

            val created = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List", description = "A description"))
            }.body<TodoListResponseContract>()

            val response = client.put(todoListUrl(created.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoListRequestContract(name = "My List", description = null))
            }

            response.status shouldBe HttpStatusCode.OK
            response.body<TodoListResponseContract>().description shouldBe null
        }

        test("returns 400 for empty name") {
            val client = createAuthenticatedTestClient()

            val created = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Original"))
            }.body<TodoListResponseContract>()

            val response = client.put(todoListUrl(created.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoListRequestContract(name = ""))
            }

            response.shouldBeContractViolation(bodyError("/name", ErrorCode.INVALID_SIZE))
        }

        test("returns 404 when todo list does not exist") {
            val client = createAuthenticatedTestClient()

            val response = client.put(todoListUrl(UUID.randomUUID())) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoListRequestContract(name = "Updated"))
            }

            response.status shouldBe HttpStatusCode.NotFound
        }
    }

    context("DELETE /api/v1/todo-lists/{list-id}") {
        test("deletes a todo list") {
            val client = createAuthenticatedTestClient()

            val created = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "To delete"))
            }.body<TodoListResponseContract>()

            val deleteResponse = client.delete(todoListUrl(created.id))
            deleteResponse.status shouldBe HttpStatusCode.NoContent

            val getResponse = client.get(todoListUrl(created.id))
            getResponse.status shouldBe HttpStatusCode.NotFound
        }

        test("cascade deletes todos within the list") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "List with todos"))
            }.body<TodoListResponseContract>()

            client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Todo in list"))
            }

            val deleteResponse = client.delete(todoListUrl(list.id))
            deleteResponse.status shouldBe HttpStatusCode.NoContent

            val listResponse = client.get(todoListsUrl())
            listResponse.body<ListTodoListsResponseContract>().data shouldHaveSize 0
        }

        test("returns 404 when todo list does not exist") {
            val client = createAuthenticatedTestClient()

            val response = client.delete(todoListUrl(UUID.randomUUID()))

            response.status shouldBe HttpStatusCode.NotFound
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 0
        }
    }

    context("POST /api/v1/todo-lists/{list-id}/todos") {
        test("creates a todo in a list") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val response = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "My Todo"))
            }

            response.status shouldBe HttpStatusCode.Created
            val todo = response.body<TodoResponseContract>()
            assertSoftly(todo) {
                name shouldBe "My Todo"
                completed shouldBe false
                completedAt shouldBe null
                createdBy shouldBe "test-user-id"
                id shouldNotBe null
                createdAt shouldNotBe null
                updatedAt shouldNotBe null
            }
        }

        test("returns 400 for empty todo name") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val response = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = ""))
            }

            response.shouldBeContractViolation(bodyError("/name", ErrorCode.INVALID_SIZE))
        }

        test("returns 404 for unknown list") {
            val client = createAuthenticatedTestClient()

            val response = client.post(todoUrl(UUID.randomUUID())) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "My Todo"))
            }

            response.status shouldBe HttpStatusCode.NotFound
        }

        test("returns 404 for a list deleted before its tuples") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Gone"))
            }.body<TodoListResponseContract>()
            client.delete(todoListUrl(list.id)).status shouldBe HttpStatusCode.NoContent

            // The list's tuples stay until the job runs, so the check passes and the insert finds no list.
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 1
            val response = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Late"))
            }

            response.status shouldBe HttpStatusCode.NotFound
        }
    }

    context("GET /api/v1/todo-lists/{list-id}/todos") {
        test("returns empty list when no todos exist in list") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "Empty List"))
            }.body<TodoListResponseContract>()

            val response = client.get(todoUrl(list.id))

            response.status shouldBe HttpStatusCode.OK
            response.body<ListTodosResponseContract>().data shouldHaveSize 0
        }

        test("returns todos in the list") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "First"))
            }
            client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Second"))
            }

            val response = client.get(todoUrl(list.id))

            response.status shouldBe HttpStatusCode.OK
            response.body<ListTodosResponseContract>().data shouldHaveSize 2
        }

        test("completed=true returns only completed todos") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val created = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Task"))
            }.body<TodoResponseContract>()

            client.put(todoItemUrl(list.id, created.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoRequestContract(name = "Task", completed = true))
            }
            client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Incomplete task"))
            }

            val response = client.get(todoUrl(list.id)) {
                parameter("completed", "true")
            }

            response.status shouldBe HttpStatusCode.OK
            val body = response.body<ListTodosResponseContract>()
            body.data shouldHaveSize 1
            body.data[0].name shouldBe "Task"
        }

        test("returns 404 for unknown list") {
            val client = createAuthenticatedTestClient()

            val response = client.get(todoUrl(UUID.randomUUID()))

            response.status shouldBe HttpStatusCode.NotFound
        }

        test("todos are isolated from other lists") {
            val client = createAuthenticatedTestClient()

            val listA = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "List A"))
            }.body<TodoListResponseContract>()
            val listB = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "List B"))
            }.body<TodoListResponseContract>()

            client.post(todoUrl(listA.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "List A todo"))
            }

            val response = client.get(todoUrl(listB.id))

            response.status shouldBe HttpStatusCode.OK
            response.body<ListTodosResponseContract>().data shouldHaveSize 0
        }
    }

    context("GET /api/v1/todo-lists/{list-id}/todos/{todo-id}") {
        test("returns a todo by id") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val created = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "My Todo"))
            }.body<TodoResponseContract>()

            val response = client.get(todoItemUrl(list.id, created.id))

            response.status shouldBe HttpStatusCode.OK
            val todo = response.body<TodoResponseContract>()
            assertSoftly(todo) {
                id shouldBe created.id
                name shouldBe "My Todo"
                completed shouldBe false
            }
        }

        test("returns 404 when todo does not exist") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val response = client.get(todoItemUrl(list.id, UUID.randomUUID().toString()))

            response.status shouldBe HttpStatusCode.NotFound
        }

        test("returns 404 for unknown list") {
            val client = createAuthenticatedTestClient()

            val response = client.get(todoItemUrl(UUID.randomUUID().toString(), UUID.randomUUID().toString()))

            response.status shouldBe HttpStatusCode.NotFound
        }
    }

    context("PUT /api/v1/todo-lists/{list-id}/todos/{todo-id}") {
        test("updates name and marks complete") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val created = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Original"))
            }.body<TodoResponseContract>()

            val response = client.put(todoItemUrl(list.id, created.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoRequestContract(name = "Updated", completed = true))
            }

            response.status shouldBe HttpStatusCode.OK
            val updated = response.body<TodoResponseContract>()
            assertSoftly(updated) {
                id shouldBe created.id
                name shouldBe "Updated"
                completed shouldBe true
                completedAt shouldNotBe null
            }
        }

        test("returns 400 for empty name") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val created = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "Original"))
            }.body<TodoResponseContract>()

            val response = client.put(todoItemUrl(list.id, created.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoRequestContract(name = "", completed = false))
            }

            response.shouldBeContractViolation(bodyError("/name", ErrorCode.INVALID_SIZE))
        }

        test("returns 404 when todo does not exist") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val response = client.put(todoItemUrl(list.id, UUID.randomUUID().toString())) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoRequestContract(name = "Updated", completed = false))
            }

            response.status shouldBe HttpStatusCode.NotFound
        }
    }

    context("DELETE /api/v1/todo-lists/{list-id}/todos/{todo-id}") {
        test("deletes a todo") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val created = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "To delete"))
            }.body<TodoResponseContract>()

            val deleteResponse = client.delete(todoItemUrl(list.id, created.id))
            deleteResponse.status shouldBe HttpStatusCode.NoContent

            val listResponse = client.get(todoUrl(list.id))
            listResponse.body<ListTodosResponseContract>().data shouldHaveSize 0
        }

        test("deleting a todo removes its parent_list tuple") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val created = client.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "To delete"))
            }.body<TodoResponseContract>()

            // Sanity: the todo's parent_list link exists before deletion, so the emptiness asserted
            // afterwards is meaningful (and the read helper isn't vacuously returning nothing).
            fgaTuplesWithUser("todo", "todo_list:${list.id}", "parent_list") shouldHaveSize 1

            client.delete(todoItemUrl(list.id, created.id)).status shouldBe HttpStatusCode.NoContent

            // The delete committed a job to remove the tuple; it's still there until the job runs.
            fgaTuplesWithUser("todo", "todo_list:${list.id}", "parent_list") shouldHaveSize 1
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 1
            runDueJobs()
            fgaTuplesWithUser("todo", "todo_list:${list.id}", "parent_list").shouldBeEmpty()
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 0
        }

        test("returns 404 when todo does not exist") {
            val client = createAuthenticatedTestClient()

            val list = client.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "My List"))
            }.body<TodoListResponseContract>()

            val response = client.delete(todoItemUrl(list.id, UUID.randomUUID().toString()))

            response.status shouldBe HttpStatusCode.NotFound
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 0
        }
    }

    context("user isolation") {
        test("listTodoLists only returns lists belonging to the authenticated user") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())

            clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A - First"))
            }
            clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A - Second"))
            }
            clientB.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User B - First"))
            }

            val responseA = clientA.get(todoListsUrl())
            val responseB = clientB.get(todoListsUrl())

            responseA.status shouldBe HttpStatusCode.OK
            responseB.status shouldBe HttpStatusCode.OK
            responseA.body<ListTodoListsResponseContract>().data shouldHaveSize 2
            responseB.body<ListTodoListsResponseContract>().data shouldHaveSize 1
        }

        test("listTodoLists includes lists shared with, not just created by, the authenticated user") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())
            val authorizationService = application.get<AuthorizationService>()

            val listA = clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A list"))
            }.body<TodoListResponseContract>()
            clientB.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User B list"))
            }

            authorizationService.writeTuples(listOf(
                AuthorizationTuple.UserRelation(
                    "test-user-id-2", "viewer", AuthorizationResource.TodoList(UUID.fromString(listA.id)),
                )
            ))

            val responseB = clientB.get(todoListsUrl())

            responseB.status shouldBe HttpStatusCode.OK
            val namesB = responseB.body<ListTodoListsResponseContract>().data.map { it.name }
            namesB shouldHaveSize 2
            namesB shouldContain "User A list"
            namesB shouldContain "User B list"
        }

        test("other user cannot access another user's list or its todos") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())

            val list = clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A list"))
            }.body<TodoListResponseContract>()

            val todo = clientA.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "User A todo"))
            }.body<TodoResponseContract>()

            clientB.get(todoListUrl(list.id)).status shouldBe HttpStatusCode.NotFound
            clientB.get(todoUrl(list.id)).status shouldBe HttpStatusCode.NotFound
            clientB.get(todoItemUrl(list.id, todo.id)).status shouldBe HttpStatusCode.NotFound
            clientB.delete(todoListUrl(list.id)).status shouldBe HttpStatusCode.NotFound
            clientB.delete(todoItemUrl(list.id, todo.id)).status shouldBe HttpStatusCode.NotFound
        }

        test("a viewer can read a shared list and its todos, but cannot mutate them") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())
            val authorizationService = application.get<AuthorizationService>()

            val list = clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A list"))
            }.body<TodoListResponseContract>()

            val todo = clientA.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "User A todo"))
            }.body<TodoResponseContract>()

            authorizationService.writeTuples(listOf(
                AuthorizationTuple.UserRelation(
                    "test-user-id-2", "viewer", AuthorizationResource.TodoList(UUID.fromString(list.id)),
                )
            ))

            clientB.get(todoListUrl(list.id)).status shouldBe HttpStatusCode.OK
            clientB.get(todoUrl(list.id)).status shouldBe HttpStatusCode.OK
            clientB.get(todoItemUrl(list.id, todo.id)).status shouldBe HttpStatusCode.OK

            val createResponse = clientB.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "User B todo"))
            }
            createResponse.status shouldBe HttpStatusCode.Forbidden
            createResponse.body<ProblemDetailsContract>().detail shouldContain "can_write"
            createResponse.body<ProblemDetailsContract>().detail shouldContain "listId=${list.id}"

            val deleteTodoResponse = clientB.delete(todoItemUrl(list.id, todo.id))
            deleteTodoResponse.status shouldBe HttpStatusCode.Forbidden
            deleteTodoResponse.body<ProblemDetailsContract>().detail shouldContain "can_delete"
            deleteTodoResponse.body<ProblemDetailsContract>().detail shouldContain "todoId=${todo.id}"

            clientB.put(todoItemUrl(list.id, todo.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoRequestContract(name = "Renamed by B", completed = false))
            }.status shouldBe HttpStatusCode.Forbidden
            clientB.put(todoListUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoListRequestContract(name = "Renamed by B"))
            }.status shouldBe HttpStatusCode.Forbidden
            clientB.delete(todoListUrl(list.id)).status shouldBe HttpStatusCode.Forbidden
        }

        test("an editor can change a shared list and its todos, but cannot delete them") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())

            val list = clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A list"))
            }.body<TodoListResponseContract>()
            val todo = clientA.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "User A todo"))
            }.body<TodoResponseContract>()
            application.get<AuthorizationService>().writeTuples(listOf(
                AuthorizationTuple.UserRelation(
                    "test-user-id-2", "editor", AuthorizationResource.TodoList(UUID.fromString(list.id)),
                )
            ))

            clientB.put(todoListUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoListRequestContract(name = "Renamed by B"))
            }.body<TodoListResponseContract>().name shouldBe "Renamed by B"
            clientB.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "User B todo"))
            }.status shouldBe HttpStatusCode.Created
            clientB.put(todoItemUrl(list.id, todo.id)) {
                contentType(ContentType.Application.Json)
                setBody(UpdateTodoRequestContract(name = "Done by B", completed = true))
            }.status shouldBe HttpStatusCode.OK

            val deleteListResponse = clientB.delete(todoListUrl(list.id))
            deleteListResponse.status shouldBe HttpStatusCode.Forbidden
            deleteListResponse.body<ProblemDetailsContract>().detail shouldBe
                "Forbidden: missing 'can_delete' on listId=${list.id}"
            clientB.delete(todoItemUrl(list.id, todo.id)).status shouldBe HttpStatusCode.Forbidden
        }

        test("deleting a list removes every tuple involving it — shares and child todo links included") {
            val clientA = createAuthenticatedTestClient()
            val clientB = createAuthenticatedTestClient(secondTestSession())
            val authorizationService = application.get<AuthorizationService>()

            val list = clientA.post(todoListsUrl()) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoListRequestContract(name = "User A list"))
            }.body<TodoListResponseContract>()
            clientA.post(todoUrl(list.id)) {
                contentType(ContentType.Application.Json)
                setBody(CreateTodoRequestContract(name = "User A todo"))
            }

            // Share with B, so the list carries a viewer tuple alongside A's owner tuple and the
            // todo's parent_list link — three distinct tuples that must all be cleaned up.
            authorizationService.writeTuples(listOf(
                AuthorizationTuple.UserRelation(
                    "test-user-id-2", "viewer", AuthorizationResource.TodoList(UUID.fromString(list.id)),
                )
            ))
            clientB.get(todoListsUrl()).body<ListTodoListsResponseContract>()
                .data.map { it.id } shouldContain list.id

            // Sanity: the three tuples really exist before deletion, so the emptiness asserted
            // afterwards is meaningful (and the read helper isn't vacuously returning nothing).
            fgaTuplesWithObject("todo_list:${list.id}") shouldHaveSize 2 // A's owner + B's viewer
            fgaTuplesWithUser("todo", "todo_list:${list.id}", "parent_list") shouldHaveSize 1 // the todo link

            clientA.delete(todoListUrl(list.id)).status shouldBe HttpStatusCode.NoContent
            // B stops seeing the list at once: listings only return lists whose rows exist.
            clientB.get(todoListsUrl()).body<ListTodoListsResponseContract>()
                .data.map { it.id } shouldNotContain list.id
            // The tuples go when the job committed with the delete runs.
            fgaTuplesWithObject("todo_list:${list.id}") shouldHaveSize 2
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 1
            runDueJobs()
            jobCount(DeleteTuplesJobHandler.KIND) shouldBe 0

            // Nothing should reference the deleted list (owner + viewer gone) and no orphaned
            // parent_list link should remain for its cascade-deleted todos.
            fgaTuplesWithObject("todo_list:${list.id}").shouldBeEmpty()
            fgaTuplesWithUser("todo", "todo_list:${list.id}", "parent_list").shouldBeEmpty()
            // The share is gone behaviourally too: B no longer sees the list.
            clientB.get(todoListsUrl()).body<ListTodoListsResponseContract>()
                .data.map { it.id } shouldNotContain list.id
        }
    }

}) {
    companion object {
        private const val BASE_URL = "/api/v1/todo-lists"

        fun todoListsUrl() = BASE_URL
        fun todoListUrl(id: Any) = "$BASE_URL/$id"
        fun todoUrl(listId: Any) = "$BASE_URL/$listId/todos"
        fun todoItemUrl(listId: Any, todoId: Any) = "$BASE_URL/$listId/todos/$todoId"
    }
}

/** Long bodies are cut short in test names. */
private const val BODY_LABEL_LENGTH = 40

private suspend fun HttpResponse.shouldBeContractViolation(error: ErrorItemContract) {
    status shouldBe HttpStatusCode.BadRequest
    val problem = body<ProblemDetailsContract>()
    assertSoftly(problem) {
        type shouldBe ProblemDetailsDefaults.BadRequest.TYPE
        detail shouldBe ProblemDetailsDefaults.BadRequest.CONTRACT_VIOLATION
        errors shouldBe listOf(error)
    }
}
