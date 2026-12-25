package com.example.core.repository

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getError
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import org.jooq.exception.DataAccessException
import org.jooq.exception.IntegrityConstraintViolationException

class RepositoryErrorHandlingTest : FunSpec({
    test("returns the block's value") {
        runWrappingError { 1 } shouldBe Ok(1)
    }

    test("rethrows a cancellation instead of wrapping it") {
        shouldThrow<CancellationException> {
            runWrappingError { throw CancellationException("cancelled") }
        }
    }

    test("wraps a constraint violation") {
        runWrappingError { throw IntegrityConstraintViolationException("violated") }
            .getError().shouldBeInstanceOf<RepositoryError.RecordConstraintViolation>()
    }

    test("wraps any other exception as unhandled") {
        runWrappingError { throw DataAccessException("failed") }
            .getError().shouldBeInstanceOf<RepositoryError.UnhandledException>()
    }
})
