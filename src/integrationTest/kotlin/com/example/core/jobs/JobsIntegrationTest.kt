package com.example.core.jobs

import com.example.IntegrationTestBase
import com.example.IntegrationTestBase.Companion.testJobsConfig
import com.example.config.configureJobs
import com.example.generated.db.tables.references.JOB
import com.example.resultTransactionCoroutine
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.server.application.*
import io.ktor.server.testing.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.koin.dsl.module
import org.koin.ktor.ext.get
import org.koin.ktor.plugin.KoinIsolated
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val FLAKY = JobKind("test.flaky")
private val RECURRING = JobKind("test.recurring")

/** Fails its first `failures` runs (from the payload) per job, then succeeds; records each payload it's given. */
private class Flaky(override val kind: JobKind = FLAKY) : JobHandler {
    val runs = ConcurrentLinkedQueue<JsonObject>()
    private val failures = mutableMapOf<String, AtomicInteger>()

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> {
        runs.add(payload)
        val failed = synchronized(failures) { failures.getOrPut(payload.toString()) { AtomicInteger() } }
        val allowed = payload["failures"]?.jsonPrimitive?.int ?: 0
        return if (failed.getAndIncrement() < allowed) Err(JobError("not yet")) else Ok(Unit)
    }
}

/** Runs for longer than its kind's timeout. */
private class Slow : JobHandler {
    override val kind = JobKind("test.slow", timeout = 100.milliseconds)

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> {
        delay(10.seconds)
        return Ok(Unit)
    }
}

private val BROKEN = JobKind("test.broken")

/** Throws an Error, not an Exception, as a handler that isn't written yet would. */
private class Broken : JobHandler {
    override val kind = BROKEN

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> = TODO("not written yet")
}

private class Recurring : JobHandler {
    val runs = AtomicInteger()
    override val kind = RECURRING
    override val interval: Duration = 1.hours

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> {
        runs.incrementAndGet()
        return Ok(Unit)
    }
}

class JobsIntegrationTest : IntegrationTestBase({
    val repository = JobRepository()
    fun dsl() = application.get<DSLContext>()
    fun worker(vararg handlers: JobHandler) = JobWorker(
        dsl(), repository, handlers.toList(), testJobsConfig(workers = 0), SimpleMeterRegistry(),
        OpenTelemetry.noop().getTracer("test"),
    )
    suspend fun enqueue(failures: Int = 0, n: Int = 0, kind: JobKind = FLAKY) =
        repository.enqueue(dsl(), kind, buildJsonObject { put("failures", failures); put("n", n) }).isOk shouldBe true
    suspend fun job() = dsl().selectFrom(JOB).awaitSingle()
    suspend fun makeDue() = dsl().update(JOB).set(JOB.RUN_AT, DSL.field("now()", JOB.RUN_AT.dataType)).awaitSingle()

    test("started workers run enqueued jobs until stopped") {
        val handler = Flaky()
        val worker = JobWorker(
            dsl(), repository, listOf(handler), testJobsConfig(workers = 2), SimpleMeterRegistry(),
            OpenTelemetry.noop().getTracer("test"),
        )
        val running = worker.start(this)

        repeat(3) { enqueue(n = it) }
        eventually(5.seconds) { jobCount(FLAKY) shouldBe 0 }

        worker.stop()
        running.join()
        handler.runs shouldHaveSize 3
    }

    test("workers stop claiming as soon as shutdown starts, before requests drain") {
        val handler = Flaky()
        val worker = JobWorker(
            dsl(), repository, listOf(handler), testJobsConfig(workers = 1), SimpleMeterRegistry(),
            OpenTelemetry.noop().getTracer("test"),
        )
        val app = TestApplication {
            application {
                install(KoinIsolated) {
                    modules(module { single { worker }; single { testJobsConfig(workers = 1) } })
                }
                configureJobs(gracePeriod = 5.seconds)
            }
        }
        app.start()
        try {
            app.application.monitor.raise(ApplicationStopPreparing, app.application.environment)
            // A loop finishes the claim it's in, so wait out one poll interval before there's a job to claim.
            delay(1.5.seconds)
            enqueue()
            delay(3.seconds) // three more poll intervals
            jobCount(FLAKY) shouldBe 1
            handler.runs shouldHaveSize 0
        } finally {
            app.stop()
        }
    }

    test("a handler that throws an Error fails its run, and the worker keeps running jobs") {
        val handler = Flaky()
        val worker = JobWorker(
            dsl(), repository, listOf(Broken(), handler), testJobsConfig(workers = 1), SimpleMeterRegistry(),
            OpenTelemetry.noop().getTracer("test"),
        )
        enqueue(kind = BROKEN)
        val running = worker.start(this)

        enqueue(n = 1)
        eventually(5.seconds) { jobCount(FLAKY) shouldBe 0 }

        worker.stop()
        running.join()
        val broken = job()
        broken.kind shouldBe BROKEN.name
        broken.attempts shouldBe 1
        broken.lastError shouldBe "An operation is not implemented: not written yet"
    }

    test("a failed job is retried later, and deleted once it succeeds") {
        val worker = worker(Flaky())
        enqueue(failures = 1)

        worker.runDue(10) shouldBe 1
        val failed = job()
        failed.attempts shouldBe 1
        failed.lastError shouldBe "not yet"
        failed.lockedUntil shouldBe null
        worker.runDue(10) shouldBe 0 // not due until its backoff passes

        makeDue()
        worker.runDue(10) shouldBe 1
        jobCount(FLAKY) shouldBe 0
    }

    test("a job that fails its kind's maxAttempts times is dead: kept, but never claimed again") {
        val kind = JobKind(FLAKY.name, maxAttempts = 2)
        val worker = worker(Flaky(kind))
        enqueue(failures = Int.MAX_VALUE, kind = kind)
        job().maxAttempts shouldBe 2

        worker.runDue(10) shouldBe 1
        makeDue()
        worker.runDue(10) shouldBe 1
        makeDue()
        worker.runDue(10) shouldBe 0

        job().attempts shouldBe 2
    }

    test("a run that outlasts its kind's timeout fails, and is retried") {
        val worker = worker(Slow())
        repository.enqueue(dsl(), Slow().kind, JsonObject(emptyMap())).isOk shouldBe true

        worker.runDue(10) shouldBe 1
        val failed = job()
        failed.attempts shouldBe 1
        failed.lastError shouldBe "timed out after 100ms"
        failed.lockedUntil shouldBe null
    }

    test("a job is reclaimed once its lease passes, and not before") {
        val handler = Flaky()
        val worker = worker(handler)
        enqueue()
        dsl().update(JOB).set(JOB.LOCKED_UNTIL, DSL.field("now() + interval '1 minute'", JOB.RUN_AT.dataType))
            .awaitSingle()

        worker.runDue(10) shouldBe 0

        dsl().update(JOB).set(JOB.LOCKED_UNTIL, DSL.field("now() - interval '1 second'", JOB.RUN_AT.dataType))
            .awaitSingle()
        worker.runDue(10) shouldBe 1
        handler.runs shouldHaveSize 1
        jobCount(FLAKY) shouldBe 0
    }

    test("concurrent workers never claim the same job") {
        val handler = Flaky()
        val first = worker(handler)
        val second = worker(handler)
        repeat(20) { enqueue(n = it) }

        val ran = coroutineScope {
            listOf(first, second).map { async { it.runDue(20) } }.awaitAll()
        }

        ran.sum() shouldBe 20
        handler.runs.map { it["n"] } shouldContainExactlyInAnyOrder (0 until 20).map { JsonPrimitive(it) }
        jobCount(FLAKY) shouldBe 0
    }

    test("a recurring job has one row, which is rescheduled after each run") {
        val handler = Recurring()

        worker(handler).runDue(10) shouldBe 1
        worker(handler).runDue(10) shouldBe 0 // registering again changes nothing, and it isn't due

        handler.runs.get() shouldBe 1
        val row = job()
        row.uniqueKey shouldBe RECURRING.name
        row.attempts shouldBe 0
        row.lockedUntil shouldBe null
        row.runAt.shouldNotBeNull()
    }

    test("sampling the queue reports due, dead and lag per kind, and zeros for an empty kind it runs") {
        suspend fun insert(kind: String, runAt: String, attempts: Int = 0, lockedUntil: String? = null) {
            dsl().insertInto(JOB)
                .set(JOB.KIND, kind)
                .set(JOB.RUN_AT, DSL.field(runAt, JOB.RUN_AT.dataType))
                .set(JOB.ATTEMPTS, attempts)
                .set(JOB.LOCKED_UNTIL, lockedUntil?.let { DSL.field(it, JOB.LOCKED_UNTIL.dataType) })
                .awaitSingle()
        }
        insert(FLAKY.name, "now() - interval '10 minutes'") // due, and the oldest
        insert(FLAKY.name, "now() - interval '1 minute'") // due
        insert(FLAKY.name, "now() + interval '1 hour'") // not due yet
        insert(FLAKY.name, "now() - interval '1 hour'", lockedUntil = "now() + interval '1 minute'") // running
        insert(FLAKY.name, "now() - interval '1 day'", attempts = 20) // dead
        insert("test.removed", "now()", attempts = 20) // dead, of a kind no handler runs

        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val worker = JobWorker(
            dsl(), repository, listOf(Flaky(), Recurring()), testJobsConfig(workers = 0), registry,
            OpenTelemetry.noop().getTracer("test"),
        )
        worker.sampleQueue()

        val lines = registry.scrape().lines().filter { it.startsWith("jobs_") }
        fun value(name: String, kind: String) =
            lines.single { it.startsWith("$name{kind=\"$kind\"}") }.substringAfterLast(' ').toDouble()
        value("jobs_due", FLAKY.name) shouldBe 2.0
        value("jobs_dead", FLAKY.name) shouldBe 1.0
        value("jobs_lag_seconds", FLAKY.name) shouldBeGreaterThanOrEqual 600.0
        value("jobs_lag_seconds", FLAKY.name) shouldBeLessThan 660.0
        value("jobs_dead", "test.removed") shouldBe 1.0
        value("jobs_due", RECURRING.name) shouldBe 0.0
        value("jobs_lag_seconds", RECURRING.name) shouldBe 0.0
    }

    test("purge deletes dead and orphaned jobs untouched for the retention period, and nothing else") {
        val old = DSL.field("now() - interval '2 days'", JOB.UPDATED_AT.dataType)
        suspend fun insert(kind: String, dead: Boolean, stale: Boolean) {
            val updatedAt = if (stale) old else DSL.field("now()", JOB.UPDATED_AT.dataType)
            dsl().insertInto(JOB)
                .set(JOB.KIND, kind)
                .set(JOB.PAYLOAD, org.jooq.JSONB.valueOf("""{"label":"$kind/$dead/$stale"}"""))
                .set(JOB.ATTEMPTS, if (dead) 20 else 0)
                .set(JOB.UPDATED_AT, updatedAt)
                .awaitSingle()
        }
        insert(FLAKY.name, dead = true, stale = true) // purged
        insert(FLAKY.name, dead = true, stale = false)
        insert("test.removed", dead = false, stale = true) // purged: no handler runs it
        insert("test.removed", dead = false, stale = false)
        insert(FLAKY.name, dead = false, stale = true) // live, and its kind is registered

        val worker = worker(Flaky())
        PurgeJobHandler(dsl(), repository, retention = 1.days) { worker.kinds }
            .handle(JsonObject(emptyMap())).isOk shouldBe true

        dsl().select(JOB.PAYLOAD).from(JOB).asFlow().toList().map { it.value1()?.data() }
            .shouldContainExactlyInAnyOrder(
                """{"label": "${FLAKY.name}/true/false"}""",
                """{"label": "test.removed/false/false"}""",
                """{"label": "${FLAKY.name}/false/true"}""",
            )
    }

    test("purge deletes a backlog larger than one batch") {
        // More than two batches of dead, stale jobs, and one live job that stays.
        dsl().query(
            "INSERT INTO job (kind, payload, attempts, updated_at) " +
                "SELECT '${FLAKY.name}', '{}', 20, now() - interval '2 days' FROM generate_series(1, 2500)",
        ).awaitSingle()
        dsl().insertInto(JOB).set(JOB.KIND, FLAKY.name).set(JOB.PAYLOAD, org.jooq.JSONB.valueOf("{}")).awaitSingle()

        val worker = worker(Flaky())
        PurgeJobHandler(dsl(), repository, retention = 1.days) { worker.kinds }
            .handle(JsonObject(emptyMap())).isOk shouldBe true

        dsl().selectCount().from(JOB).awaitSingle().value1() shouldBe 1
    }

    test("purge keeps a dead job retried while the purge waited for it") {
        dsl().query(
            "INSERT INTO job (kind, payload, attempts, updated_at) " +
                "VALUES ('${FLAKY.name}', '{}', 20, now() - interval '2 days')",
        ).awaitSingle()
        val worker = worker(Flaky())
        val purge = PurgeJobHandler(dsl(), repository, retention = 1.days) { worker.kinds }

        coroutineScope {
            val purged = dsl().resultTransactionCoroutine { c ->
                // Retry the dead job by hand, and hold its lock until the purge is waiting for it.
                c.dsl().query("UPDATE job SET attempts = 0, updated_at = now()").awaitSingle()
                val running = async { purge.handle(JsonObject(emptyMap())) }
                eventually(5.seconds) { lockWaits() shouldBe 1 }
                Ok(running)
            }
            requireNotNull(purged.get()).await().isOk shouldBe true
        }

        job().attempts shouldBe 0
    }

    test("a recurring job's claims aren't counted, so runs that are never recorded don't kill it") {
        repository.register(dsl(), RECURRING).isOk shouldBe true
        repeat(RECURRING.maxAttempts + 5) {
            repository.claim(dsl(), listOf(RECURRING.name), 1, 1.minutes).get().orEmpty() shouldHaveSize 1
            // The run is never recorded, as if its replica stopped: its lease runs out.
            dsl().query("UPDATE job SET locked_until = now() - interval '1 second'").awaitSingle()
        }

        job().attempts shouldBe 0
    }
})
