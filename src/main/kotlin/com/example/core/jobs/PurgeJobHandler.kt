package com.example.core.jobs

import com.example.core.repository.deleteInBatches
import com.example.core.repository.toUnit
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.mapError
import com.github.michaelbull.result.onOk
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonObject
import org.jooq.DSLContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private val logger = KotlinLogging.logger {}

/**
 * Hourly, deletes jobs untouched for [retention] (`JOBS_RETENTION`) that are dead, or of a kind no handler here
 * runs: a schedule removed from code, or an enqueued kind no version handles any more. The wait keeps a rolling
 * deploy or a rollback from losing jobs the other version still runs.
 *
 * [registeredKinds] is read at each run, since the worker that knows them also runs this.
 */
class PurgeJobHandler(
    private val dsl: DSLContext,
    private val repository: JobRepository,
    private val retention: Duration,
    private val registeredKinds: () -> Set<String>,
) : JobHandler {
    override val kind = KIND
    override val interval: Duration = 1.hours

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> =
        deleteInBatches { repository.purge(dsl, registeredKinds(), retention, it) }
            .onOk { if (it > 0) logger.info { "Purged $it dead or orphaned jobs" } }
            .toUnit()
            .mapError { JobError("purge failed", it.cause) }

    companion object {
        val KIND = JobKind("jobs.purge_dead")
    }
}
