package com.example.config

import com.example.core.idempotency.Idempotency
import com.example.core.idempotency.IdempotencyRepository
import com.example.core.idempotency.PurgeIdempotencyKeysJobHandler
import com.example.core.jobs.JobHandler
import io.ktor.server.application.*
import io.ktor.server.config.*
import kotlinx.serialization.Serializable
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module
import kotlin.time.Duration

fun Application.idempotencyModule(): Module {
    val config: IdempotencyConfig = property("idempotency")
    return idempotencyModule(config)
}

fun idempotencyModule(config: IdempotencyConfig): Module = module {
    single { config }
    single { IdempotencyRepository() }
    single { Idempotency(get(), config.ttlDuration) }
    single { PurgeIdempotencyKeysJobHandler(get(), get(), config.ttlDuration) } bind JobHandler::class
}

/** [ttl]: how long an idempotency key is remembered, as a duration such as `24h`. */
@Serializable
data class IdempotencyConfig(val ttl: String = "24h") {
    val ttlDuration: Duration get() = Duration.parse(ttl)

    init {
        require(ttlDuration.isPositive()) { "idempotency.ttl must be positive" }
    }
}
