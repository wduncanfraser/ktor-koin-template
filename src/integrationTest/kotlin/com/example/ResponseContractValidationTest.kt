package com.example

import com.atlassian.oai.validator.model.SimpleResponse
import com.example.generated.api.models.CreateTodoListRequestContract
import com.example.todolist.api.TodoListControllerIntegrationTest.Companion.todoListUrl
import com.example.todolist.api.TodoListControllerIntegrationTest.Companion.todoListsUrl
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Proves the response check runs: every other test passing under it would look the same if it silently checked
 * nothing.
 */
class ResponseContractValidationTest : IntegrationTestBase({
    /** The violation keys for [body] with [headers] as the response to `GET` [path] with [status]. */
    fun violationKeys(
        path: String,
        body: String,
        headers: Map<String, String> = mapOf(HttpHeaders.ETag to "\"1\""),
        status: HttpStatusCode = HttpStatusCode.OK,
        contentType: ContentType = ContentType.Application.Json,
    ): List<String> {
        val builder = SimpleResponse.Builder(status.value).withContentType(contentType.toString()).withBody(body)
        headers.forEach { (name, value) -> builder.withHeader(name, value) }
        return ResponseContract.violations(HttpMethod.Get, path, builder.build()).map { it.key }
    }

    suspend fun createdList(): Pair<String, JsonObject> {
        val client = createAuthenticatedTestClient()
        val created = client.post(todoListsUrl()) {
            contentType(ContentType.Application.Json)
            setBody(CreateTodoListRequestContract(name = "List"))
        }
        val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        val path = todoListUrl(checkNotNull(body["id"]).toString().trim('"'))
        val read = client.get(path)
        read.status shouldBe HttpStatusCode.OK
        return path to Json.parseToJsonElement(read.bodyAsText()).jsonObject
    }

    test("every test client checks its responses") {
        createTestClient().pluginOrNull(ResponseContractValidation).shouldNotBeNull()
        createAuthenticatedTestClient().pluginOrNull(ResponseContractValidation).shouldNotBeNull()
    }

    test("a real response meets the contract") {
        val (path, body) = createdList()
        violationKeys(path, body.toString()).shouldBeEmpty()
    }

    test("a body without a required member breaks it") {
        val (path, body) = createdList()
        violationKeys(path, JsonObject(body - "version").toString()) shouldContain
            "validation.response.body.schema.required"
    }

    test("an undocumented member breaks it") {
        val (path, body) = createdList()
        violationKeys(path, JsonObject(body + ("owner" to JsonPrimitive("a"))).toString()) shouldContain
            "validation.response.body.schema.additionalProperties"
    }

    test("a 200 without its ETag breaks it") {
        val (path, body) = createdList()
        violationKeys(path, body.toString(), headers = emptyMap()) shouldContain "validation.response.header.missing"
    }

    test("an ETag that isn't the version in double quotes breaks it") {
        val (path, body) = createdList()
        listOf("1", "W/\"1\"", "\"\"", "\"0\"", "\"abc\"").forEach { etag ->
            violationKeys(path, body.toString(), headers = mapOf(HttpHeaders.ETag to etag)) shouldContain
                "validation.response.header.schema.pattern"
        }
    }

    test("an error response that isn't a Problem breaks it") {
        val (path, _) = createdList()
        val notFound = HttpStatusCode.NotFound
        violationKeys(path, """{"error":"gone"}""", emptyMap(), notFound, ContentType.Application.ProblemJson)
            .shouldContain("validation.response.body.schema.required")
        violationKeys(path, """{"error":"gone"}""", emptyMap(), notFound)
            .shouldContain("validation.response.contentType.notAllowed")
    }

    test("a path the specification doesn't describe isn't checked") {
        violationKeys("/health/live", "{}").shouldBeEmpty()
    }
})
