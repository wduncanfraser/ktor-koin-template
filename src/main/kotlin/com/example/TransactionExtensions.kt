package com.example

import com.github.michaelbull.result.Result
import io.opentelemetry.context.Context
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.reactor.mono
import org.jooq.Configuration
import org.jooq.DSLContext

private class ResultRollbackException(val result: Any?) : Throwable()

/**
 * Runs [transactional] inside a jOOQ R2DBC transaction, automatically rolling back if the returned
 * [Result] is an error.
 *
 * ### R2DBC rollback behaviour
 * With an R2DBC [org.jooq.DSLContext], jOOQ manages transactions via [DSLContext.transactionPublisher],
 * which commits on successful completion of the inner [org.reactivestreams.Publisher] and rolls back
 * when that publisher signals an error (`onError`). There is no direct coroutine equivalent of
 * `transactionCoroutine` that works with R2DBC.
 *
 * Rolling back explicitly via `dsl().rollback().awaitSingle()` is not viable because jOOQ's
 * R2DBC rollback publisher is void (it never emits `onNext`), so `awaitSingle()` throws
 * [NoSuchElementException].
 *
 * Instead, when [transactional] returns an [com.github.michaelbull.result.Err], a
 * [ResultRollbackException] carrying the result is thrown inside the `mono` block. This signals
 * `onError` to the reactive chain, causing [DSLContext.transactionPublisher] to issue the rollback. The
 * exception is then caught outside the publisher to return the original [com.github.michaelbull.result.Err]
 * value to the caller.
 */
suspend fun <T : Result<*, *>> DSLContext.resultTransactionCoroutine(
    transactional: suspend (Configuration) -> T,
): T {
    // `mono` starts a fresh coroutine that doesn't inherit the caller's context, which would drop
    // the current OpenTelemetry span — orphaning every DB/Redis/OpenFGA span emitted inside the
    // transaction into its own trace. Capture the active context and reinstate it so those spans
    // nest under the request span. See TracingIntegrationTest.
    val otelContext = Context.current()
    return try {
        transactionPublisher { trx ->
            // Unconfined runs the transaction body on the thread jOOQ/R2DBC calls back on instead of
            // hopping to another pool; there is no dispatcher for callers to inject here.
            @Suppress("InjectDispatcher")
            mono(Dispatchers.Unconfined + otelContext.asContextElement()) {
                val result = transactional(trx)
                if (result.isErr) {
                    throw ResultRollbackException(result)
                }
                result
            }
        }.awaitSingle()
    } catch (e: ResultRollbackException) {
        @Suppress("UNCHECKED_CAST")
        e.result as T
    }
}

/**
 * Runs [transactional] like [resultTransactionCoroutine], in a `REPEATABLE READ READ ONLY` transaction, so
 * every statement in it sees the same snapshot. Use it when several reads must agree, such as a paged
 * listing's count and page.
 *
 * [resultTransactionCoroutine] doesn't give that: under Postgres's default isolation (READ COMMITTED) each
 * statement takes a new snapshot, so a write committed between two statements is visible to the second
 * only. A read-only REPEATABLE READ transaction never fails with a serialization error.
 *
 * jOOQ's R2DBC [DSLContext.transactionPublisher] takes no isolation options, so the transaction's first
 * statement sets them (Postgres accepts `SET TRANSACTION` only before any query).
 */
suspend fun <T : Result<*, *>> DSLContext.resultReadSnapshotCoroutine(
    transactional: suspend (Configuration) -> T,
): T = resultTransactionCoroutine { c ->
    // Completes without a row count, so awaitSingle() would fail.
    c.dsl().query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY").awaitFirstOrNull()
    transactional(c)
}
