package com.example.config

import com.sksamuel.cohort.HealthCheck
import com.sksamuel.cohort.HealthCheckResult
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.config.property
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Tag
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.r2dbc.v1_0.R2dbcTelemetry
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.postgresql.PostgresqlConnectionFactoryProvider
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DefaultConfiguration
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.ktor.ext.inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

/**
 * Method to run a noop query in jooq. This triggers all jooq class loading
 */
/**
 * Opens the pool's connections in the background. Startup doesn't wait for Postgres: if it's down, the service still
 * starts, `/health/ready` reports it unready, and connections open once it answers.
 */
fun Application.warmupDatabase() {
    val pool by inject<ConnectionPool>()
    pool.warmup().subscribe(
        { opened -> logger.debug { "Opened $opened database connections" } },
        { cause -> logger.warn(cause) { "Database warmup failed; connections will open on first use" } },
    )
}

fun Application.databaseModule(): Module {
    val databaseConfig: DatabaseConfig = property("database")
    return databaseModule(databaseConfig)
}

fun databaseModule(databaseConfig: DatabaseConfig) = module {
    single<ConnectionPool> {
        val options = ConnectionFactoryOptions.builder()
            .from(ConnectionFactoryOptions.parse(databaseConfig.url))
            .option(ConnectionFactoryOptions.USER, databaseConfig.user)
            .option(ConnectionFactoryOptions.PASSWORD, databaseConfig.password)
            // Postgres cancels any statement that runs longer, so a runaway query can't hold a connection.
            .option(
                PostgresqlConnectionFactoryProvider.STATEMENT_TIMEOUT,
                databaseConfig.statementTimeoutDuration.toJavaDuration(),
            )
            .build()
        val connectionFactory = ConnectionFactories.get(options)
        // Wrap the factory so each query emits a `db.*` client span under the current request span.
        val tracedConnectionFactory = R2dbcTelemetry.create(get<OpenTelemetry>())
            .wrapConnectionFactory(connectionFactory, options)
        ConnectionPool(
            ConnectionPoolConfiguration.builder(tracedConnectionFactory)
                .initialSize(databaseConfig.poolSize)
                .maxSize(databaseConfig.poolSize)
                // Fail instead of waiting forever for a connection when Postgres is slow or down.
                .maxAcquireTime(databaseConfig.acquireTimeoutDuration.toJavaDuration())
                .build()
        )
    }
    single<DSLContext> {
        // Disable logo and tips before configuring jooq
        System.setProperty("org.jooq.no-logo", "true")
        System.setProperty("org.jooq.no-tips", "true")
        val config = DefaultConfiguration().apply {
            setConnectionFactory(get<ConnectionPool>())
            setSQLDialect(SQLDialect.POSTGRES)
        }
        DSL.using(config)
    }
}

/**
 * [acquireTimeout] (`DATABASE_ACQUIRETIMEOUT`): the longest a caller waits for a pool connection, as a duration such
 * as `5s`. [statementTimeout] (`DATABASE_STATEMENTTIMEOUT`): Postgres's `statement_timeout` on every pooled
 * connection. Hitting either fails the call, which a request answers with a 500.
 */
@Serializable
data class DatabaseConfig(
    val url: String,
    val user: String,
    val password: String,
    val poolSize: Int,
    val acquireTimeout: String,
    val statementTimeout: String,
) {
    val acquireTimeoutDuration: Duration get() = Duration.parse(acquireTimeout)
    val statementTimeoutDuration: Duration get() = Duration.parse(statementTimeout)

    init {
        require(acquireTimeoutDuration.isPositive()) { "database.acquireTimeout must be positive" }
        require(statementTimeoutDuration.isPositive()) { "database.statementTimeout must be positive" }
    }
}

/**
 * Function to register a set of R2DBC [ConnectionPool] metrics to a [PrometheusMeterRegistry]
 */
fun ConnectionPool.bindTo(registry: PrometheusMeterRegistry) {
    metrics.ifPresent { metrics ->
        val tags = listOf(Tag.of("name", this.metadata.name))

        Gauge.builder("r2dbc.pool.connections.acquired", metrics) { it.acquiredSize().toDouble() }
            .description("Connections currently acquired from the pool")
            .tags(tags)
            .register(registry)
        Gauge.builder("r2dbc.pool.connections.allocated", metrics) { it.allocatedSize().toDouble() }
            .description("Total connections currently allocated in the pool")
            .tags(tags)
            .register(registry)
        Gauge.builder("r2dbc.pool.connections.idle", metrics) { it.idleSize().toDouble() }
            .description("Connections currently idle in the pool")
            .tags(tags)
            .register(registry)
        Gauge.builder("r2dbc.pool.connections.pending", metrics) { it.pendingAcquireSize().toDouble() }
            .description("Pending connection acquisition requests")
            .tags(tags)
            .register(registry)
        Gauge.builder("r2dbc.pool.connections.max.allocated", metrics) { it.maxAllocatedSize.toDouble() }
            .description("Maximum connections allowed in the pool")
            .tags(tags)
            .register(registry)
    }
}

/** Ready only when Postgres answers a query within [timeout]. */
class PostgresHealthCheck(
    private val ctx: DSLContext,
    private val timeout: Duration = 2.seconds,
    override val name: String = "postgres",
) : HealthCheck {
    override suspend fun check(): HealthCheckResult = runCatching {
        withTimeout(timeout) { ctx.selectOne().awaitSingle() }
    }.fold(
        onSuccess = { HealthCheckResult.healthy("Postgres answered") },
        onFailure = { HealthCheckResult.unhealthy("Postgres didn't answer", it) },
    )
}
