package com.example.core.idempotency

import com.example.core.repository.RepositoryResult
import com.example.core.repository.runWrappingError
import com.example.core.repository.toNotFoundIfNull
import com.example.core.repository.toUnit
import com.example.generated.db.tables.references.IDEMPOTENCY_KEY
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import java.time.Instant
import kotlin.time.Duration

/**
 * The `idempotency_key` table. Times are the database's (`now()`), so replicas with skewed clocks agree on which keys
 * have expired.
 */
class IdempotencyRepository {
    /**
     * Inserts [key]'s row, or takes over a row of the same key older than [ttl]. Pass the create's transaction: the row
     * is then locked until it commits, and a concurrent request with the same key waits here for it.
     *
     * Returns true if this request now owns the key, false if a live row has it.
     */
    suspend fun claim(ctx: DSLContext, key: IdempotencyKey, ttl: Duration): RepositoryResult<Boolean> =
        runWrappingError {
            ctx.insertInto(IDEMPOTENCY_KEY)
                .set(IDEMPOTENCY_KEY.USER_ID, key.userId)
                .set(IDEMPOTENCY_KEY.KEY, key.key)
                .set(IDEMPOTENCY_KEY.FINGERPRINT, key.fingerprint)
                .onConflict(IDEMPOTENCY_KEY.USER_ID, IDEMPOTENCY_KEY.KEY)
                .doUpdate()
                .set(IDEMPOTENCY_KEY.FINGERPRINT, key.fingerprint)
                .setNull(IDEMPOTENCY_KEY.RESPONSE_STATUS)
                .setNull(IDEMPOTENCY_KEY.RESPONSE_BODY)
                .set(IDEMPOTENCY_KEY.CREATED_AT, DSL.currentInstant())
                .where(IDEMPOTENCY_KEY.CREATED_AT.le(ago(ttl)))
                .returning(IDEMPOTENCY_KEY.USER_ID)
                .awaitFirstOrNull() != null
        }

    /** The live row of [key], as committed by the request that owns it. */
    suspend fun get(ctx: DSLContext, key: IdempotencyKey): RepositoryResult<StoredKey> = runWrappingError {
        ctx.select(IDEMPOTENCY_KEY.FINGERPRINT, IDEMPOTENCY_KEY.RESPONSE_STATUS, IDEMPOTENCY_KEY.RESPONSE_BODY)
            .from(IDEMPOTENCY_KEY)
            .where(IDEMPOTENCY_KEY.USER_ID.eq(key.userId))
            .and(IDEMPOTENCY_KEY.KEY.eq(key.key))
            .awaitFirstOrNull()
            ?.let { row ->
                val status = row[IDEMPOTENCY_KEY.RESPONSE_STATUS]
                val body = row[IDEMPOTENCY_KEY.RESPONSE_BODY]
                StoredKey(
                    fingerprint = requireNotNull(row[IDEMPOTENCY_KEY.FINGERPRINT]),
                    response = if (status != null && body != null) StoredResponse(status, body) else null,
                )
            }
    }.toNotFoundIfNull()

    /** Stores the response a retry of [key] replays. Pass the transaction that claimed it. */
    suspend fun complete(ctx: DSLContext, key: IdempotencyKey, response: StoredResponse): RepositoryResult<Unit> =
        runWrappingError {
            ctx.update(IDEMPOTENCY_KEY)
                .set(IDEMPOTENCY_KEY.RESPONSE_STATUS, response.status)
                .set(IDEMPOTENCY_KEY.RESPONSE_BODY, response.body)
                .where(IDEMPOTENCY_KEY.USER_ID.eq(key.userId))
                .and(IDEMPOTENCY_KEY.KEY.eq(key.key))
                .awaitSingle()
        }.toUnit()

    /**
     * Deletes up to [limit] keys older than [ttl]: they're expired, and a new request with one of them would take it
     * over anyway.
     *
     * Returns the number deleted.
     */
    suspend fun purgeExpired(ctx: DSLContext, ttl: Duration, limit: Int): RepositoryResult<Int> = runWrappingError {
        val isExpired = IDEMPOTENCY_KEY.CREATED_AT.le(ago(ttl))
        val expired = DSL.select(IDEMPOTENCY_KEY.USER_ID, IDEMPOTENCY_KEY.KEY).from(IDEMPOTENCY_KEY)
            .where(isExpired)
            .limit(limit)
        // The expiry is checked again outside the subquery: a key a request took over while the delete waited for its
        // lock has a new created_at, and must stay.
        ctx.deleteFrom(IDEMPOTENCY_KEY)
            .where(DSL.row(IDEMPOTENCY_KEY.USER_ID, IDEMPOTENCY_KEY.KEY).`in`(expired))
            .and(isExpired)
            .awaitSingle()
    }

    private fun ago(duration: Duration): Field<Instant?> = DSL.field(
        "now() - {0} * interval '1 millisecond'",
        IDEMPOTENCY_KEY.CREATED_AT.dataType,
        DSL.inline(duration.inWholeMilliseconds),
    )
}
