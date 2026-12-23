package com.example.config

import com.example.core.authorization.DeleteTuplesJobHandler
import com.example.core.jobs.JobHandler
import com.example.core.jobs.JobQueue
import com.example.core.jobs.JobWorker
import com.example.core.jobs.PurgeJobHandler
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module
import org.koin.ktor.ext.inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

fun Application.jobsModule(): Module {
    val config: JobsConfig = property("jobs")
    return jobsModule(config)
}

fun jobsModule(config: JobsConfig): Module = module {
    single { config }
    single { JobQueue() }
    single { JobWorker(get(), get(), getAll(), get(), get<PrometheusMeterRegistry>(), get()) }
    single { DeleteTuplesJobHandler(get()) } bind JobHandler::class
    single {
        PurgeJobHandler(get(), get(), config.retentionDuration) { get<JobWorker>().kinds }
    } bind JobHandler::class
}

/**
 * Starts the job workers with the application and stops them with it: on shutdown they finish their current jobs,
 * for up to the shutdown grace period. A job still running then is reclaimed once its lease passes.
 */
fun Application.configureJobs() {
    val worker by inject<JobWorker>()
    val config by inject<JobsConfig>()
    val gracePeriod = environment.config.propertyOrNull("ktor.deployment.shutdownGracePeriod")
        ?.getString()?.toLong()?.milliseconds
        ?: DEFAULT_GRACE_PERIOD
    var running: Job? = null

    monitor.subscribe(ApplicationStarted) {
        if (config.workers > 0) running = worker.start(this)
    }
    monitor.subscribe(ApplicationStopping) {
        worker.stop()
        running?.let { job ->
            runBlocking { withTimeoutOrNull(gracePeriod) { job.join() } }
            job.cancel()
        }
    }
}

private val DEFAULT_GRACE_PERIOD = 5000.milliseconds

/**
 * [workers]: how many jobs this replica runs at once. 0 runs none; enqueueing still works.
 *
 * [retention]: how long a dead or orphaned job is kept before it's purged, as a duration such as `336h`.
 *
 * [pollInterval]: how long an idle worker waits before looking for due jobs again, as a duration such as `1s`.
 */
@Serializable
data class JobsConfig(val workers: Int = 2, val retention: String = "336h", val pollInterval: String = "1s") {
    val retentionDuration: Duration get() = Duration.parse(retention)
    val pollIntervalDuration: Duration get() = Duration.parse(pollInterval)

    init {
        require(workers >= 0) { "jobs.workers must be 0 or more" }
        require(retentionDuration.isPositive()) { "jobs.retention must be positive" }
        require(pollIntervalDuration.isPositive()) { "jobs.pollInterval must be positive" }
    }
}
