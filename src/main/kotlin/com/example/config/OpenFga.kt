package com.example.config

import com.example.core.authorization.AuthorizationService
import com.example.core.authorization.DeleteTuplesJobHandler
import com.example.core.authorization.OpenFgaAuthorizationService
import com.example.core.jobs.JobHandler
import com.sksamuel.cohort.HealthCheck
import com.sksamuel.cohort.HealthCheckResult
import io.ktor.server.application.Application
import io.opentelemetry.api.OpenTelemetry
import io.ktor.server.config.property
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

fun Application.openFgaModule(): Module {
    val config: OpenFgaConfig = property("openfga")
    return openFgaModule(config)
}

fun openFgaModule(config: OpenFgaConfig) = module {
    single {
        OpenFgaAuthorizationService(config, get(), get<OpenTelemetry>().propagators.textMapPropagator)
    } bind AuthorizationService::class
    single { DeleteTuplesJobHandler(get()) } bind JobHandler::class
}

/**
 * [storeId], when set, is used directly and is the recommended way to point at a store: OpenFGA store *names* are
 * not unique. Resolving by [storeName] is the convenient default for local/dev and tests, where provisioning creates
 * exactly one `todo` store; if several stores have the name, the lookup fails. Set `OPENFGA_STOREID` in any shared
 * environment.
 */
@Serializable
data class OpenFgaConfig(
    val apiUrl: String,
    val storeName: String,
    val storeId: String?,
)

/** Ready when OpenFGA answers with the store and model resolved, within [timeout]. */
class OpenFgaHealthCheck(
    private val service: OpenFgaAuthorizationService,
    private val timeout: Duration = 2.seconds,
    override val name: String = "openfga",
) : HealthCheck {
    override suspend fun check(): HealthCheckResult = runCatching {
        withTimeout(timeout) { service.ping() }
    }.fold(
        onSuccess = { HealthCheckResult.healthy("OpenFGA answered") },
        onFailure = { HealthCheckResult.unhealthy("OpenFGA didn't answer", it) },
    )
}
