package com.example.config

import com.example.IntegrationTestBase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.OpenTelemetry
import io.r2dbc.pool.ConnectionPool
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.reactive.awaitSingle
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** SQLSTATE `query_canceled`: what Postgres reports when `statement_timeout` cancels a statement. */
private const val QUERY_CANCELED = "57014"

class DatabaseTimeoutsIntegrationTest : IntegrationTestBase({
    // A one-connection pool with short limits, built by the same Koin module the service uses.
    fun database() = koinApplication {
        modules(
            module { single<OpenTelemetry> { OpenTelemetry.noop() } },
            databaseModule(
                databaseConfig(poolSize = 1).copy(acquireTimeout = "500ms", statementTimeout = "200ms"),
            ),
        )
    }.koin

    test("a statement that outlasts the statement timeout is cancelled by Postgres") {
        val koin = database()
        try {
            val error = shouldThrow<DataAccessException> {
                koin.get<DSLContext>().query("select pg_sleep(2)").awaitSingle()
            }
            error.sqlState() shouldBe QUERY_CANCELED
        } finally {
            koin.get<ConnectionPool>().disposeLater().awaitFirstOrNull()
        }
    }

    test("waiting for a connection fails after the acquire timeout instead of hanging") {
        val koin = database()
        val pool = koin.get<ConnectionPool>()
        val held = pool.create().awaitSingle()
        try {
            val waited = measureTime {
                shouldThrowAny { pool.create().awaitSingle() }
            }
            waited shouldBeLessThan 3.seconds
        } finally {
            held.close().awaitFirstOrNull()
            pool.disposeLater().awaitFirstOrNull()
        }
    }
})
