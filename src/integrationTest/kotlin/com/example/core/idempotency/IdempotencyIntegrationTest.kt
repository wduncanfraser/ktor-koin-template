package com.example.core.idempotency

import com.example.IntegrationTestBase
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.headerError
import com.example.core.validation.ErrorCode
import com.example.generated.api.models.ProblemDetailsContract
import com.example.generated.api.models.TodoListResponseContract
import com.example.generated.db.tables.references.IDEMPOTENCY_KEY
import com.example.generated.db.tables.references.TODO
import com.example.generated.db.tables.references.TODO_LIST
import com.example.resultTransactionCoroutine
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.serialization.json.JsonObject
import org.jooq.DSLContext
import org.jooq.Table
import org.jooq.impl.DSL
import org.koin.ktor.ext.get
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val LISTS_URL = "/api/v1/todo-lists"
private const val GROCERIES = """{"name":"Groceries"}"""

private suspend fun HttpClient.createList(body: String = GROCERIES, key: String? = null): HttpResponse =
    post(LISTS_URL) {
        contentType(ContentType.Application.Json)
        key?.let { header("Idempotency-Key", it) }
        setBody(body)
    }

private suspend fun HttpClient.createTodo(listId: Any, body: String, key: String? = null): HttpResponse =
    post("$LISTS_URL/$listId/todos") {
        contentType(ContentType.Application.Json)
        key?.let { header("Idempotency-Key", it) }
        setBody(body)
    }

class IdempotencyIntegrationTest : IntegrationTestBase({
    suspend fun count(table: Table<*>): Int =
        application.get<DSLContext>().selectCount().from(table).awaitSingle().value1()

    /** Makes [key] older than the default 24-hour TTL. */
    suspend fun expire(key: String) {
        application.get<DSLContext>().update(IDEMPOTENCY_KEY)
            .set(IDEMPOTENCY_KEY.CREATED_AT, DSL.field("now() - interval '25 hours'", Instant::class.java))
            .where(IDEMPOTENCY_KEY.KEY.eq(key))
            .awaitSingle()
    }

    suspend fun storedKeys(): List<String?> = application.get<DSLContext>()
        .select(IDEMPOTENCY_KEY.KEY).from(IDEMPOTENCY_KEY).asFlow().map { it.value1() }.toList()

    suspend fun reusedKey(response: HttpResponse) {
        response.status shouldBe HttpStatusCode.UnprocessableEntity
        val problem = response.body<ProblemDetailsContract>()
        problem.type shouldBe ProblemDetailsDefaults.IdempotencyKeyReused.TYPE
        problem.errors shouldBe listOf(headerError("Idempotency-Key", ErrorCode.IDEMPOTENCY_KEY_REUSED))
    }

    test("without a key, every request creates") {
        val client = createAuthenticatedTestClient()

        client.createList().status shouldBe HttpStatusCode.Created
        client.createList().status shouldBe HttpStatusCode.Created

        count(TODO_LIST) shouldBe 2
    }

    test("a retry with the same key and body replays the first response and creates nothing") {
        val client = createAuthenticatedTestClient()
        val first = client.createList(key = "key-1")
        val list = first.body<TodoListResponseContract>()

        val retry = client.createList(key = "key-1")

        retry.status shouldBe HttpStatusCode.Created
        retry.bodyAsText() shouldBe first.bodyAsText()
        count(TODO_LIST) shouldBe 1
        fgaTuplesWithObject("todo_list:${list.id}") shouldHaveSize 1
    }

    test("a todo create replays the same way") {
        val client = createAuthenticatedTestClient()
        val listId = client.createList().body<TodoListResponseContract>().id
        val body = """{"name":"Milk"}"""

        val first = client.createTodo(listId, body, key = "key-1")
        val retry = client.createTodo(listId, body, key = "key-1")

        first.status shouldBe HttpStatusCode.Created
        retry.bodyAsText() shouldBe first.bodyAsText()
        count(TODO) shouldBe 1
    }

    test("a key reused with another body, or on another endpoint, is a 422 naming the header") {
        val client = createAuthenticatedTestClient()
        val listId = client.createList(key = "key-1").body<TodoListResponseContract>().id

        reusedKey(client.createList(body = """{"name":"Hardware"}""", key = "key-1"))
        reusedKey(client.createTodo(listId, GROCERIES, key = "key-1"))
        count(TODO_LIST) shouldBe 1
    }

    test("keys are scoped to their user") {
        val first = createAuthenticatedTestClient().createList(key = "key-1").body<TodoListResponseContract>()
        val second = createAuthenticatedTestClient(secondTestSession()).createList(key = "key-1")
            .body<TodoListResponseContract>()

        second.id shouldNotBe first.id
        count(TODO_LIST) shouldBe 2
    }

    test("a request that fails isn't remembered, so its key can be retried") {
        val client = createAuthenticatedTestClient()
        val gone = client.createList().body<TodoListResponseContract>().id
        val listId = client.createList().body<TodoListResponseContract>().id
        // Only the row: its tuples stay, so the permission check passes, the key is claimed, and the insert fails.
        application.get<DSLContext>().deleteFrom(TODO_LIST).where(TODO_LIST.ID.eq(UUID.fromString(gone))).awaitSingle()
        val body = """{"name":"Milk"}"""

        client.createTodo(gone, body, key = "key-1").status shouldBe HttpStatusCode.NotFound
        count(IDEMPOTENCY_KEY) shouldBe 0
        // A remembered key would make this, another path, a reused key.
        client.createTodo(listId, body, key = "key-1").status shouldBe HttpStatusCode.Created

        count(TODO) shouldBe 1
    }

    test("concurrent requests with one key create once, and both get the first response") {
        val client = createAuthenticatedTestClient()

        val responses = coroutineScope {
            List(2) { async { client.createList(key = "key-1") } }.awaitAll()
        }

        responses.map { it.status } shouldContainExactly listOf(HttpStatusCode.Created, HttpStatusCode.Created)
        responses[1].bodyAsText() shouldBe responses[0].bodyAsText()
        count(TODO_LIST) shouldBe 1
    }

    test("a request with a key in use waits for the transaction that holds it, then replays its response") {
        val ctx = application.get<DSLContext>()
        val idempotency = application.get<Idempotency>()
        val request = IdempotentRequest<String>(IdempotencyKey("user", "key-1", "fingerprint"), 201) { it }
        suspend fun create(value: String, hold: Duration) = ctx.resultTransactionCoroutine { c ->
            idempotency.run(c.dsl(), request, { it }) {
                delay(hold)
                Ok(value)
            }
        }

        val (first, second) = coroutineScope {
            val first = async { create("first", hold = 1.seconds) }
            delay(200.milliseconds)
            first to async { create("second", hold = Duration.ZERO) }
        }.let { (first, second) -> first.await() to second.await() }

        first shouldBe Ok(Idempotent.Created("first", StoredResponse(201, "first")))
        second shouldBe Ok(Idempotent.Replayed(StoredResponse(201, "first")))
    }

    test("an expired key is taken over, and the purge job deletes expired keys") {
        val client = createAuthenticatedTestClient()
        val first = client.createList(key = "old").body<TodoListResponseContract>()
        client.createList(key = "live").status shouldBe HttpStatusCode.Created
        expire("old")

        val again = client.createList(key = "old").body<TodoListResponseContract>()
        again.id shouldNotBe first.id

        expire("old")
        runDueJobs()

        storedKeys() shouldBe listOf("live")
    }

    test("the purge job deletes a backlog larger than one batch") {
        // More than two batches of expired keys, and one live key that stays.
        application.get<DSLContext>().query(
            "INSERT INTO idempotency_key (user_id, key, fingerprint, created_at) " +
                "SELECT 'purge-user', 'k' || n, 'f', now() - interval '25 hours' FROM generate_series(1, 2500) n",
        ).awaitSingle()
        createAuthenticatedTestClient().createList(key = "live").status shouldBe HttpStatusCode.Created

        // Run directly: the recurring schedule was registered once, and each test empties the job table.
        PurgeIdempotencyKeysJobHandler(application.get(), application.get(), ttl = 24.hours)
            .handle(JsonObject(emptyMap())).isOk shouldBe true

        storedKeys() shouldBe listOf("live")
    }

    test("the purge keeps a key taken over while the purge waited for it") {
        val dsl = application.get<DSLContext>()
        dsl.query(
            "INSERT INTO idempotency_key (user_id, key, fingerprint, created_at) " +
                "VALUES ('purge-user', 'taken-over', 'f', now() - interval '25 hours')",
        ).awaitSingle()
        val purge = PurgeIdempotencyKeysJobHandler(dsl, application.get(), ttl = 24.hours)

        coroutineScope {
            val purged = dsl.resultTransactionCoroutine { c ->
                // A request takes the expired key over, and holds its lock until the purge is waiting for it.
                c.dsl().query("UPDATE idempotency_key SET created_at = now()").awaitSingle()
                val running = async { purge.handle(JsonObject(emptyMap())) }
                eventually(5.seconds) { lockWaits() shouldBe 1 }
                Ok(running)
            }
            requireNotNull(purged.get()).await().isOk shouldBe true
        }

        storedKeys() shouldBe listOf("taken-over")
    }

    listOf(
        "" to ErrorCode.INVALID_SIZE,
        "k".repeat(256) to ErrorCode.INVALID_SIZE,
    ).forEach { (key, code) ->
        test("a key of ${key.length} characters is a 400 naming the header") {
            val response = createAuthenticatedTestClient().createList(key = key)

            response.status shouldBe HttpStatusCode.BadRequest
            response.body<ProblemDetailsContract>().errors shouldBe listOf(headerError("Idempotency-Key", code))
            count(TODO_LIST) shouldBe 0
        }
    }
})
