package com.example.core.authorization

import com.example.IntegrationTestBase
import com.example.IntegrationTestBase.Companion.OPENFGA_IMAGE
import com.example.IntegrationTestBase.Companion.openfga
import com.example.config.OpenFgaConfig
import com.github.michaelbull.result.getError
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.context.propagation.TextMapPropagator
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.ktor.ext.get
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

class OpenFgaAuthorizationServiceIntegrationTest : IntegrationTestBase({
    test("writeTuples surfaces an invalid relation as WriteFailed, not an uncaught exception") {
        val authorizationService = application.get<AuthorizationService>()

        // "owner" is a real relation in fga/authorization-model.fga, but only defined on
        // todo_list — not on todo — so the real OpenFGA server rejects this as invalid rather
        // than accepting the write, exercising the exception-handling path rather than a normal
        // success/failure result.
        val result = authorizationService.writeTuples(
            listOf(
                AuthorizationTuple.UserRelation(
                    userId = "test-user-id",
                    relation = "owner",
                    resource = AuthorizationResource.Todo(id = UUID.randomUUID(), todoListId = UUID.randomUUID()),
                ),
            ),
        )

        result.isErr shouldBe true
        result.getError().shouldBeInstanceOf<AuthorizationError.WriteFailed>()
    }

    context("deleteTuples") {
        /** A list owned by one user and viewed by another, with one todo linked to it. */
        class Shared(val list: AuthorizationResource.TodoList, val todo: AuthorizationResource.Todo) {
            val owner = "owner-${UUID.randomUUID()}"
            val viewer = "viewer-${UUID.randomUUID()}"
            val viewerTuple = AuthorizationTuple.UserRelation(viewer, "viewer", list)
            val link = AuthorizationTuple.ResourceRelation(todo, "parent_list", list)
        }

        suspend fun shared(authorizationService: AuthorizationService): Shared {
            val listId = UUID.randomUUID()
            val shared = Shared(
                AuthorizationResource.TodoList(listId),
                AuthorizationResource.Todo(id = UUID.randomUUID(), todoListId = listId),
            )
            authorizationService.writeTuples(
                listOf(
                    AuthorizationTuple.UserRelation(shared.owner, "owner", shared.list),
                    shared.viewerTuple,
                    shared.link,
                ),
            ).isOk shouldBe true
            return shared
        }

        test("deletes exactly the tuples given") {
            val authorizationService = application.get<AuthorizationService>()
            val shared = shared(authorizationService)

            authorizationService.deleteTuples(listOf(shared.viewerTuple, shared.link)).isOk shouldBe true

            authorizationService.check(shared.viewer, Permission.Common.CAN_READ, shared.list).getError()
                .shouldBeInstanceOf<AuthorizationError.NotFound>()
            authorizationService.check(shared.owner, Permission.Common.CAN_DELETE, shared.list).isOk shouldBe true
            // The owner reads the todo only through its parent_list link.
            authorizationService.check(shared.owner, Permission.Common.CAN_READ, shared.todo).getError()
                .shouldBeInstanceOf<AuthorizationError.NotFound>()
        }

        test("deletes all or nothing: a tuple that doesn't exist fails the whole write") {
            val authorizationService = application.get<AuthorizationService>()
            val shared = shared(authorizationService)
            val missing = AuthorizationTuple.UserRelation("editor-${UUID.randomUUID()}", "editor", shared.list)

            authorizationService.deleteTuples(listOf(shared.viewerTuple, missing)).getError()
                .shouldBeInstanceOf<AuthorizationError.WriteFailed>()
            authorizationService.check(shared.viewer, Permission.Common.CAN_READ, shared.list).isOk shouldBe true
        }
    }

    test("deleteAllTuplesFor reports a failed delete chunk and leaves the direct relations in place") {
        // A dedicated OpenFGA that accepts only one tuple per Write, so the service's two-tuple
        // delete chunk for the list's parent links is rejected. That is the kind of failure the
        // OpenFGA SDK's non-transactional write reports as a per-tuple FAILURE instead of throwing.
        GenericContainer(OPENFGA_IMAGE).apply {
            withCommand("run")
            withEnv("OPENFGA_MAX_TUPLES_PER_WRITE", "1")
            withExposedPorts(OPENFGA_PORT)
            waitingFor(Wait.forHttp("/healthz").forPort(OPENFGA_PORT))
        }.use { container ->
            container.start()
            val apiUrl = "http://${container.host}:${container.getMappedPort(OPENFGA_PORT)}"
            val fga = RawOpenFga(apiUrl)
            val storeId = fga.createStore("todo")
            val modelId = fga.writeModel(storeId)
            val listId = UUID.randomUUID()
            val owner = "user:test-user-id|owner|todo_list:$listId"
            listOf(
                "todo_list:$listId|parent_list|todo:${UUID.randomUUID()}",
                "todo_list:$listId|parent_list|todo:${UUID.randomUUID()}",
                owner,
            ).forEach { fga.writeTuple(storeId, modelId, it) }

            val authorizationService = OpenFgaAuthorizationService(
                OpenFgaConfig(apiUrl = apiUrl, storeName = "todo", storeId = storeId),
                OpenTelemetry.noop().getTracer("test"),
                TextMapPropagator.noop(),
            )
            val result = authorizationService.deleteAllTuplesFor(AuthorizationResourceType.TodoList, listId)

            result.getError().shouldBeInstanceOf<AuthorizationError.WriteFailed>()
            // Phase 2 (direct relations) must not run after phase 1 failed.
            fga.readTuples(storeId, "todo_list:$listId") shouldContainExactly listOf(owner)
        }
    }

    test("a store name more than one store has is refused, and OPENFGA_STOREID still picks one") {
        val apiUrl = "http://${openfga.host}:${openfga.getMappedPort(OPENFGA_PORT)}"
        val fga = RawOpenFga(apiUrl)
        val name = "duplicate-${UUID.randomUUID()}"
        val first = fga.createStore(name)
        fga.writeModel(first)
        fga.createStore(name)

        fun service(storeId: String?) = OpenFgaAuthorizationService(
            OpenFgaConfig(apiUrl = apiUrl, storeName = name, storeId = storeId),
            OpenTelemetry.noop().getTracer("test"),
            TextMapPropagator.noop(),
        )

        shouldThrow<IllegalStateException> { service(storeId = null).ping() }.message shouldBe
            "2 OpenFGA stores are named '$name'; set OPENFGA_STOREID to choose one"
        service(storeId = first).ping()
    }

    test("requests to OpenFGA carry the caller's trace context") {
        // A stand-in that records each request's traceparent: the real OpenFGA doesn't report what it received.
        val received = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                synchronized(received) { received += exchange.requestHeaders.getFirst("traceparent") }
                exchange.sendResponseHeaders(HttpURLConnection.HTTP_BAD_REQUEST, -1)
                exchange.close()
            }
            start()
        }
        try {
            val openTelemetry =
                OpenTelemetry.propagating(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            val service = OpenFgaAuthorizationService(
                OpenFgaConfig(apiUrl = "http://127.0.0.1:${server.address.port}", storeName = "todo", storeId = null),
                openTelemetry.getTracer("test"),
                openTelemetry.propagators.textMapPropagator,
            )
            val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
            val span = Span.wrap(
                SpanContext.create(traceId, "00f067aa0ba902b7", TraceFlags.getSampled(), TraceState.getDefault()),
            )

            withContext(span.asContextElement()) { runCatching { service.ping() } }

            synchronized(received) { received.shouldNotBeEmpty().first() }.shouldNotBeNull() shouldContain traceId
        } finally {
            server.stop(0)
        }
    }
})

private const val OPENFGA_PORT = 8080

/** Minimal OpenFGA REST client for setting up an isolated store with hand-written models. */
private class RawOpenFga(private val apiUrl: String) {
    private val http = HttpClient.newHttpClient()

    fun createStore(name: String): String =
        post("/stores", """{"name":"$name"}""").getValue("id").jsonPrimitive.content

    fun writeModel(storeId: String): String {
        val body = """
            {"schema_version":"1.1","type_definitions":[
              {"type":"user"},
              {"type":"todo_list","relations":{"owner":{"this":{}}},
               "metadata":{"relations":{"owner":{"directly_related_user_types":[{"type":"user"}]}}}},
              {"type":"todo","relations":{"parent_list":{"this":{}}},
               "metadata":{"relations":{"parent_list":{"directly_related_user_types":[{"type":"todo_list"}]}}}}
            ]}
        """.trimIndent()
        val response = post("/stores/$storeId/authorization-models", body)
        return response.getValue("authorization_model_id").jsonPrimitive.content
    }

    /** Writes one tuple given as `"user|relation|object"`. */
    fun writeTuple(storeId: String, modelId: String, tuple: String) {
        val (user, relation, obj) = tuple.split("|")
        val key = """{"user":"$user","relation":"$relation","object":"$obj"}"""
        post("/stores/$storeId/write", """{"authorization_model_id":"$modelId","writes":{"tuple_keys":[$key]}}""")
    }

    /** Every tuple whose object is [objectRef], as `"user|relation|object"`. */
    fun readTuples(storeId: String, objectRef: String): List<String> {
        val tuples = post("/stores/$storeId/read", """{"tuple_key":{"object":"$objectRef"}}""").getValue("tuples")
        return tuples.jsonArray.map { tuple ->
            val key = tuple.jsonObject.getValue("key").jsonObject
            listOf("user", "relation", "object").joinToString("|") { key.getValue(it).jsonPrimitive.content }
        }
    }

    private fun post(path: String, body: String): JsonObject {
        val request = HttpRequest.newBuilder(URI.create(apiUrl + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) {
            "OpenFGA $path returned ${response.statusCode()}: ${response.body()}"
        }
        return Json.parseToJsonElement(response.body()).jsonObject
    }
}
