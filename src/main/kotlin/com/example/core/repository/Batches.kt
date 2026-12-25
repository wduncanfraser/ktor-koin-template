package com.example.core.repository

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getOrElse

/**
 * The most rows a purge deletes in one statement. A backlog of any size is then deleted by short statements, each well
 * inside `statement_timeout`, instead of one that times out and rolls back every time.
 */
const val PURGE_BATCH = 1_000

/**
 * Runs [deleteBatch] with a limit of [PURGE_BATCH] until it deletes fewer rows than that, and returns the total.
 *
 * Give it a [org.jooq.DSLContext] outside a transaction, so each batch commits on its own: if the caller is stopped
 * part-way, the batches already deleted stay deleted.
 */
suspend fun deleteInBatches(deleteBatch: suspend (limit: Int) -> RepositoryResult<Int>): RepositoryResult<Int> {
    var total = 0
    var deleted: Int
    do {
        deleted = deleteBatch(PURGE_BATCH).getOrElse { return Err(it) }
        total += deleted
    } while (deleted == PURGE_BATCH)
    return Ok(total)
}
