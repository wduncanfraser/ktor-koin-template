package com.example.core.idempotency

import com.example.core.jobs.JobError
import com.example.core.jobs.JobHandler
import com.example.core.jobs.JobKind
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
 * Hourly, deletes idempotency keys older than [ttl] (`IDEMPOTENCY_TTL`). An expired key is already treated as new, so
 * this only keeps the table small.
 */
class PurgeIdempotencyKeysJobHandler(
    private val dsl: DSLContext,
    private val repository: IdempotencyRepository,
    private val ttl: Duration,
) : JobHandler {
    override val kind = KIND
    override val interval: Duration = 1.hours

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> =
        deleteInBatches { repository.purgeExpired(dsl, ttl, it) }
            .onOk { if (it > 0) logger.info { "Purged $it expired idempotency keys" } }
            .toUnit()
            .mapError { JobError("purge failed", it.cause) }

    companion object {
        val KIND = JobKind("idempotency.purge_expired")
    }
}
