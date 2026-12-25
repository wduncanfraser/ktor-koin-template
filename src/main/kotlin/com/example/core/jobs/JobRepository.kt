package com.example.core.jobs

import com.example.core.repository.RepositoryResult
import com.example.core.repository.runWrappingError
import com.example.core.repository.toUnit
import com.example.generated.db.tables.references.JOB
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.Instant
import kotlin.time.Duration

/**
 * The `job` table's queries, used only by this package: services enqueue through [JobQueue]. Times are the
 * database's (`now()`), so replicas with skewed clocks agree on what's due and whose lease has passed.
 */
class JobRepository {
    /** Inserts a job of [kind] in [ctx], the caller's transaction. */
    suspend fun enqueue(ctx: DSLContext, kind: JobKind, payload: JsonObject): RepositoryResult<Unit> =
        runWrappingError {
            ctx.insertInto(JOB)
                .set(JOB.KIND, kind.name)
                .set(JOB.PAYLOAD, JSONB.valueOf(payload.toString()))
                .set(JOB.MAX_ATTEMPTS, kind.maxAttempts)
                .awaitSingle()
        }.toUnit()

    /** Creates the row of a recurring [kind], due now, unless it exists. */
    suspend fun register(ctx: DSLContext, kind: JobKind): RepositoryResult<Unit> = runWrappingError {
        ctx.insertInto(JOB)
            .set(JOB.KIND, kind.name)
            .set(JOB.UNIQUE_KEY, kind.name)
            .set(JOB.MAX_ATTEMPTS, kind.maxAttempts)
            .onConflict(JOB.UNIQUE_KEY)
            .doNothing()
            .awaitSingle()
    }.toUnit()

    /**
     * Claims up to [limit] due jobs of [kinds], leasing each for [lease]. Rows another worker is claiming are skipped,
     * not waited for, and no transaction is held while the jobs run.
     */
    suspend fun claim(
        ctx: DSLContext,
        kinds: Collection<String>,
        limit: Int,
        lease: Duration,
    ): RepositoryResult<List<ClaimedJob>> = runWrappingError {
        val due = DSL.select(JOB.ID)
            .from(JOB)
            .where(JOB.KIND.`in`(kinds))
            .and(JOB.RUN_AT.le(now()))
            .and(JOB.ATTEMPTS.lt(JOB.MAX_ATTEMPTS))
            .and(JOB.LOCKED_UNTIL.isNull.or(JOB.LOCKED_UNTIL.lt(now())))
            .orderBy(JOB.RUN_AT)
            .limit(limit)
            .forUpdate()
            .skipLocked()
        ctx.update(JOB)
            .set(JOB.LOCKED_UNTIL, inFuture(lease))
            // A recurring job's row (it has a unique key) isn't counted: a run that's never recorded, such as one cut
            // off by a restart, would otherwise use up its attempts until it was never claimed again.
            .set(
                JOB.ATTEMPTS,
                DSL.`when`(JOB.UNIQUE_KEY.isNull, JOB.ATTEMPTS + 1).otherwise(JOB.ATTEMPTS),
            )
            .where(JOB.ID.`in`(due))
            .returning()
            .asFlow()
            .map { row ->
                ClaimedJob(
                    id = requireNotNull(row[JOB.ID]),
                    kind = requireNotNull(row[JOB.KIND]),
                    payload = Json.parseToJsonElement(requireNotNull(row[JOB.PAYLOAD]).data()).jsonObject,
                    attempts = requireNotNull(row[JOB.ATTEMPTS]),
                    maxAttempts = requireNotNull(row[JOB.MAX_ATTEMPTS]),
                    lockedUntil = requireNotNull(row[JOB.LOCKED_UNTIL]),
                )
            }
            .toList()
    }

    /** Deletes a job that succeeded, unless another worker has since reclaimed it. */
    suspend fun delete(ctx: DSLContext, job: ClaimedJob): RepositoryResult<Unit> = runWrappingError {
        ctx.deleteFrom(JOB).where(claimOf(job)).awaitSingle()
    }.toUnit()

    /**
     * Makes a job due again after [delay], recording [error] (null clears it), unless another worker has since
     * reclaimed it. [resetAttempts] is for a recurring job, which starts each run afresh.
     */
    suspend fun reschedule(
        ctx: DSLContext,
        job: ClaimedJob,
        delay: Duration,
        error: String?,
        resetAttempts: Boolean,
    ): RepositoryResult<Unit> = runWrappingError {
        ctx.update(JOB)
            .set(JOB.RUN_AT, inFuture(delay))
            .setNull(JOB.LOCKED_UNTIL)
            .set(JOB.LAST_ERROR, error)
            .set(JOB.ATTEMPTS, if (resetAttempts) DSL.inline(0) else JOB.ATTEMPTS)
            .where(claimOf(job))
            .awaitSingle()
    }.toUnit()

    /**
     * Deletes up to [limit] jobs untouched for [olderThan] that are dead, or whose kind isn't one of [registeredKinds]
     * (a schedule removed from code, or an enqueued kind no version handles any more).
     *
     * Returns the number deleted.
     */
    suspend fun purge(
        ctx: DSLContext,
        registeredKinds: Collection<String>,
        olderThan: Duration,
        limit: Int,
    ): RepositoryResult<Int> = runWrappingError {
        val condition = JOB.UPDATED_AT.lt(inFuture(-olderThan))
            .and(JOB.ATTEMPTS.ge(JOB.MAX_ATTEMPTS).or(JOB.KIND.notIn(registeredKinds)))
        val purgeable = DSL.select(JOB.ID).from(JOB).where(condition).limit(limit)
        // The condition is repeated outside the subquery: a row changed while the delete waited for its lock (a dead
        // job retried by hand) is checked again as it is now, not as the subquery saw it.
        ctx.deleteFrom(JOB).where(JOB.ID.`in`(purgeable)).and(condition).awaitSingle()
    }

    /** The queue's state per kind that has rows: one grouped scan of the table. */
    suspend fun stats(ctx: DSLContext): RepositoryResult<List<KindStats>> = runWrappingError {
        val due = JOB.ATTEMPTS.lt(JOB.MAX_ATTEMPTS)
            .and(JOB.RUN_AT.le(now()))
            .and(JOB.LOCKED_UNTIL.isNull.or(JOB.LOCKED_UNTIL.lt(now())))
        val lag = DSL.field(
            "coalesce(extract(epoch from now() - {0}), 0)",
            SQLDataType.DOUBLE,
            DSL.min(JOB.RUN_AT).filterWhere(due),
        )
        val dueCount = DSL.count().filterWhere(due)
        val deadCount = DSL.count().filterWhere(JOB.ATTEMPTS.ge(JOB.MAX_ATTEMPTS))
        ctx.select(JOB.KIND, dueCount, deadCount, lag)
            .from(JOB)
            .groupBy(JOB.KIND)
            .asFlow()
            .map { row ->
                KindStats(
                    kind = requireNotNull(row[JOB.KIND]),
                    due = row[dueCount].toLong(),
                    dead = row[deadCount].toLong(),
                    lagSeconds = row[lag] ?: 0.0,
                )
            }
            .toList()
    }

    private fun claimOf(job: ClaimedJob) = JOB.ID.eq(job.id).and(JOB.LOCKED_UNTIL.eq(job.lockedUntil))

    private fun now(): Field<Instant?> = DSL.field("now()", JOB.RUN_AT.dataType)

    private fun inFuture(delay: Duration): Field<Instant?> =
        DSL.field("now() + {0} * interval '1 millisecond'", JOB.RUN_AT.dataType, DSL.inline(delay.inWholeMilliseconds))
}
