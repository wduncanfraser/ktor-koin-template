package com.example.core.jobs

import com.example.config.JobsConfig
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.onErr
import com.github.michaelbull.result.onOk
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jooq.DSLContext
import org.slf4j.MDC
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * How much longer a claimed job's lease is than the longest handler timeout, so a job is never run twice at once: a
 * run times out before another worker can reclaim it.
 */
private val LEASE_MARGIN = 1.minutes

/** How often [JobWorker.sampleQueue] runs while the workers do. */
private val QUEUE_SAMPLE_INTERVAL = 15.seconds

/** The longest wait between retries. */
private val MAX_BACKOFF = 1.hours

/** The least a backoff is scaled by; the most is 1. */
private const val MIN_JITTER = 0.5

/** Backoff doubles per attempt until [MAX_BACKOFF]: 2^12 s is past it. */
private const val MAX_BACKOFF_EXPONENT = 12

/** The longest a worker loop waits between claims while they keep failing (the database is down). */
private val MAX_CLAIM_WAIT = 30.seconds

/**
 * The delay before retrying a job that has failed [attempts] times: 2^attempts seconds, at most an hour, scaled by a
 * random 50–100% so jobs that failed together don't retry together.
 */
fun backoff(attempts: Int, random: Random = Random.Default): Duration {
    val exponential = 2.0.pow(attempts.coerceIn(0, MAX_BACKOFF_EXPONENT)).seconds.coerceAtMost(MAX_BACKOFF)
    return exponential * (MIN_JITTER + random.nextDouble() * (1 - MIN_JITTER))
}

/**
 * How long a worker loop waits after a failed claim, given the wait after the previous one: twice as long, at most
 * [MAX_CLAIM_WAIT]. A loop's first failure waits the poll interval; a successful claim starts over. An outage is then
 * logged a few times a minute, not on every poll.
 */
fun nextClaimWait(previous: Duration): Duration = (previous * 2).coerceAtMost(MAX_CLAIM_WAIT)

/**
 * Runs due jobs with the [handlers] for their kinds. [JobsConfig.workers] loops each claim and run one job at a time,
 * and look again after [JobsConfig.pollIntervalDuration] when none is due. While claims fail, a loop waits longer each
 * time ([nextClaimWait]).
 *
 * A claim leases a job for the longest handler timeout plus [LEASE_MARGIN]; a job whose worker stopped is reclaimed
 * once that passes.
 *
 * While it runs, it samples the queue every [QUEUE_SAMPLE_INTERVAL] into gauges per kind: `jobs.due` (due and
 * unclaimed), `jobs.dead`, and `jobs.lag` (seconds the oldest due job has waited past its `run_at`). The queue is
 * shared, so every replica running workers reports the same values: aggregate with `max`, not `sum`.
 */
@Suppress("LongParameterList")
class JobWorker(
    private val dsl: DSLContext,
    private val repository: JobRepository,
    handlers: List<JobHandler>,
    private val config: JobsConfig,
    private val meterRegistry: MeterRegistry,
    private val tracer: Tracer,
) {
    private val handlers = handlers.associateBy { it.kind.name }
    private val lease = (handlers.maxOfOrNull { it.kind.timeout } ?: DEFAULT_JOB_TIMEOUT) + LEASE_MARGIN
    private val stopping = AtomicBoolean(false)
    private val registered = AtomicBoolean(false)
    @Volatile
    private var sampler: Job? = null
    private val dueGauge = MultiGauge.builder("jobs.due")
        .description("Jobs due and waiting for a worker, by kind.").register(meterRegistry)
    private val deadGauge = MultiGauge.builder("jobs.dead")
        .description("Dead jobs, kept for inspection, by kind.").register(meterRegistry)
    private val lagGauge = MultiGauge.builder("jobs.lag").baseUnit("seconds")
        .description("How long the oldest due job of each kind has waited past its run_at.").register(meterRegistry)

    /** The kinds this worker runs: a purge treats any other kind as orphaned. */
    val kinds: Set<String> get() = handlers.keys

    /** Starts [JobsConfig.workers] loops in [scope]; [stop] ends them after their current job. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        sampler = launch {
            while (isActive) {
                sampleQueue()
                delay(QUEUE_SAMPLE_INTERVAL)
            }
        }
        repeat(config.workers) {
            launch {
                var failedWait: Duration? = null
                while (isActive && !stopping.get()) {
                    val ran = claimAndRunGuarded()
                    if (ran == null) {
                        failedWait = failedWait?.let(::nextClaimWait) ?: config.pollIntervalDuration
                        delay(failedWait)
                    } else {
                        failedWait = null
                        if (ran == 0) delay(config.pollIntervalDuration)
                    }
                }
            }
        }
    }

    /** Asks the loops to stop once their current job is done, and stops sampling the queue. */
    fun stop() {
        stopping.set(true)
        sampler?.cancel()
    }

    /**
     * Samples the queue into the `jobs.due`, `jobs.dead` and `jobs.lag` gauges. Kinds this worker runs report 0 when
     * they have no rows, so their series always exist. A failed sample keeps the previous values.
     */
    suspend fun sampleQueue() {
        repository.stats(dsl)
            .onErr { logger.warn(it.cause) { "Couldn't sample the job queue" } }
            .onOk { sampled ->
                val stats = handlers.keys.associateWith { KindStats(it, 0, 0, 0.0) } + sampled.associateBy { it.kind }
                dueGauge.register(stats.values.map { MultiGauge.Row.of(Tags.of("kind", it.kind), it.due) }, true)
                deadGauge.register(stats.values.map { MultiGauge.Row.of(Tags.of("kind", it.kind), it.dead) }, true)
                lagGauge.register(stats.values.map { MultiGauge.Row.of(Tags.of("kind", it.kind), it.lagSeconds) }, true)
            }
    }

    /**
     * Creates the recurring jobs' rows, if that hasn't succeeded yet, then claims up to [limit] due jobs and runs
     * them concurrently. Returns how many it ran.
     *
     * It returns only once every claimed job has finished, so one slow job holds back the whole batch. The started
     * loops therefore claim one job at a time: a slow job holds only its own loop. Calling this with a larger
     * [limit] suits tests and one-off runs, not a worker loop.
     */
    suspend fun runDue(limit: Int): Int = claimAndRun(limit) ?: 0

    /**
     * [claimAndRun] of one job, for a worker loop: anything it throws, other than the loop's own cancellation, is
     * logged and counts as a failed claim, so the loop keeps running.
     */
    private suspend fun claimAndRunGuarded(): Int? = try {
        claimAndRun(1)
    } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.error(e) { "Job worker loop failed; it continues after a wait" }
        null
    }

    /** [runDue], but returns null when the claim failed, so a loop can wait longer. */
    private suspend fun claimAndRun(limit: Int): Int? {
        if (!registered.get()) registerSchedules()
        val jobs = repository.claim(dsl, handlers.keys, limit, lease)
            .onErr { logger.error(it.cause) { "Couldn't claim jobs" } }
            .get()
            ?: return null
        coroutineScope { jobs.map { async { run(it) } }.awaitAll() }
        return jobs.size
    }

    /** Retried by each [runDue] until it succeeds, so the service may start while Postgres is down. */
    private suspend fun registerSchedules() {
        val failure = handlers.values.filter { it.interval != null }
            .firstNotNullOfOrNull { repository.register(dsl, it.kind).getError() }
        if (failure == null) {
            registered.set(true)
        } else {
            logger.warn(failure.cause) { "Couldn't register the recurring jobs" }
        }
    }

    private suspend fun run(job: ClaimedJob) {
        val handler = handlers.getValue(job.kind)
        val span = tracer.spanBuilder("job ${job.kind}")
            .setNoParent()
            .setSpanKind(SpanKind.CONSUMER)
            .setAttribute("job.id", job.id.toString())
            .setAttribute("job.kind", job.kind)
            // A recurring job's attempts aren't counted (JobRepository.claim).
            .apply { if (handler.interval == null) setAttribute("job.attempt", job.attempts.toLong()) }
            .startSpan()
        try {
            val result = withContext(span.asContextElement()) { attempt(handler, job) }
            result.onErr {
                span.setStatus(StatusCode.ERROR, it.message)
                it.cause?.let(span::recordException)
            }
            withContext(span.asContextElement()) { record(handler, job, result.getError()) }
        } finally {
            span.end()
        }
    }

    private suspend fun attempt(handler: JobHandler, job: ClaimedJob): Result<Unit, JobError> = try {
        withTimeout(handler.kind.timeout) { handler.handle(job.payload) }
    } catch (e: TimeoutCancellationException) {
        Err(JobError("timed out after ${handler.kind.timeout}", e))
    } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
        // Only the worker's own cancellation ends the run. Anything else, an Error such as NotImplementedError or a
        // CancellationException from something the handler awaited included, is a failed attempt.
        currentCoroutineContext().ensureActive()
        Err(JobError(e.message ?: e::class.simpleName.orEmpty(), e))
    }

    /** Deletes, reschedules or retries [job] after a run that failed with [error] (null: succeeded). */
    private suspend fun record(handler: JobHandler, job: ClaimedJob, error: JobError?) {
        val interval = handler.interval
        val outcome = when {
            error == null -> "success"
            interval != null || job.attempts < job.maxAttempts -> "retry"
            else -> "dead"
        }
        val saved = when {
            interval != null -> repository.reschedule(dsl, job, interval, error?.message, resetAttempts = true)
            error == null -> repository.delete(dsl, job)
            else -> repository.reschedule(dsl, job, backoff(job.attempts), error.message, resetAttempts = false)
        }
        saved.onErr { logger.error(it.cause) { "Couldn't record the outcome of job ${job.id}" } }
        meterRegistry.counter("jobs.runs", "kind", job.kind, "outcome", outcome).increment()
        if (error != null) log(job, outcome, error, recurring = interval != null)
    }

    private fun log(job: ClaimedJob, outcome: String, error: JobError, recurring: Boolean) {
        MDC.putCloseable("job_id", job.id.toString()).use {
            MDC.putCloseable("job_kind", job.kind).use {
                val message = if (recurring) {
                    "Recurring job ${job.kind} failed: ${error.message}"
                } else {
                    "Job ${job.kind} failed (attempt ${job.attempts} of ${job.maxAttempts}): ${error.message}"
                }
                if (outcome == "dead") {
                    logger.error(error.cause) { "$message; giving up" }
                } else {
                    logger.warn(error.cause) { message }
                }
            }
        }
    }
}
