package com.example.core.jobs

import com.github.michaelbull.result.Result
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How many times a job is run before it's left dead, unless its [JobKind] says otherwise. */
const val DEFAULT_MAX_ATTEMPTS = 20

/** How long a handler may run, unless its [JobKind] says otherwise. */
val DEFAULT_JOB_TIMEOUT = 4.minutes

/**
 * A kind of job, and how its jobs run: each is tried at most [maxAttempts] times (stored in the job's row at
 * enqueue), each run for at most [timeout]. Give a kind more attempts when it must outlast a longer outage: with the
 * one-hour backoff cap, 20 attempts span about 5–9 hours.
 */
data class JobKind(
    val name: String,
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val timeout: Duration = DEFAULT_JOB_TIMEOUT,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        require(timeout.isPositive()) { "timeout must be positive" }
    }
}

/**
 * Runs one kind of job. A job runs at least once: a worker that stops mid-run (a crash, a timeout, a lost lease)
 * leaves it to be claimed again, so [handle] must be idempotent.
 */
interface JobHandler {
    /** The job kind this handles, e.g. `authorization.delete_tuples`; its name is stored in each job's row. */
    val kind: JobKind

    /**
     * How often a recurring kind runs, or null for a kind that's enqueued. A recurring kind has one row, created at
     * startup, which a worker reschedules after each run, failed or not. Its runs aren't counted as attempts, so it
     * never dies, even if a run is never recorded.
     */
    val interval: Duration?
        get() = null

    /** Runs the job. An [Err][com.github.michaelbull.result.Err] or a thrown exception retries it later. */
    suspend fun handle(payload: JsonObject): Result<Unit, JobError>
}

/** Why a job failed; [message] is stored as the job's `last_error`. */
data class JobError(val message: String, val cause: Throwable? = null)

/**
 * A job a worker has claimed. [lockedUntil] is its lease, and also identifies this claim: a worker that finishes
 * after its lease passed, and another worker reclaimed the job, can't then complete or reschedule it.
 */
data class ClaimedJob(
    val id: UUID,
    val kind: String,
    val payload: JsonObject,
    val attempts: Int,
    val maxAttempts: Int,
    val lockedUntil: Instant,
)

/**
 * The queue's state for one kind: [due] jobs waiting for a worker, [dead] jobs, and [lagSeconds], how long the oldest
 * due job has waited past its `run_at` (0 when none is due).
 */
data class KindStats(val kind: String, val due: Long, val dead: Long, val lagSeconds: Double)
