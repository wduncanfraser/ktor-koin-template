package com.example.core.jobs

import com.github.michaelbull.result.Result
import com.github.michaelbull.result.mapError
import kotlinx.serialization.json.JsonObject
import org.jooq.DSLContext

/** Why a job couldn't be enqueued. The caller can only treat it as unexpected; [cause] is for logging. */
data class EnqueueError(val cause: Throwable?)

/**
 * Adds jobs for [JobWorker]s to run. This is how services use the queue; the rest of it is internal to this package.
 */
class JobQueue(private val repository: JobRepository) {
    /**
     * Enqueues a job of [kind] with [payload], for its handler. Pass the caller's transaction as [ctx]: the job then
     * exists only if that transaction commits, so a change is never saved without its follow-up.
     */
    suspend fun enqueue(ctx: DSLContext, kind: JobKind, payload: JsonObject): Result<Unit, EnqueueError> =
        repository.enqueue(ctx, kind, payload).mapError { EnqueueError(it.cause) }
}
