package com.example.config

import com.example.core.jobs.JobHandler
import com.example.core.jobs.JobQueue
import com.example.core.jobs.JobRepository
import com.example.core.jobs.JobWorker
import com.example.core.jobs.PurgeJobHandler
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
    single { JobRepository() }
    single { JobQueue(get()) }
    single { JobWorker(get(), get(), getAll(), get(), get<PrometheusMeterRegistry>(), get()) }
    single {
        PurgeJobHandler(get(), get(), config.retentionDuration) { get<JobWorker>().kinds }
    } bind JobHandler::class
}

/**
 * Starts the job workers with the application and stops them with it: when shutdown starts they stop claiming, and
 * finish their current jobs for up to the shutdown grace period, while requests drain. A job still running then is
 * reclaimed once its lease passes.
 */
fun Application.configureJobs() =
    configureJobs(gracePeriod = property<Long>("ktor.deployment.shutdownGracePeriod").milliseconds)

/** [configureJobs], with workers given up to [gracePeriod] to finish their current jobs on shutdown. */
fun Application.configureJobs(gracePeriod: Duration) {
    val worker by inject<JobWorker>()
    val config by inject<JobsConfig>()
    var running: Job? = null

    monitor.subscribe(ApplicationStarted) {
        if (config.workers > 0) running = worker.start(this)
    }
    var drained: Job? = null

    // As soon as shutdown starts, before requests drain (ApplicationStopping is raised only after they have): stop
    // claiming, and give the running jobs the grace period alongside the requests.
    monitor.subscribe(ApplicationStopPreparing) {
        worker.stop()
        drained = running?.let { job ->
            launch {
                withTimeoutOrNull(gracePeriod) { job.join() }
                job.cancel()
            }
        }
    }
    monitor.subscribe(ApplicationStopping) {
        runBlocking { drained?.join() }
    }
}

/**
 * [workers]: how many jobs this replica runs at once. 0 runs none; enqueueing still works.
 *
 * [retention]: how long a dead or orphaned job is kept before it's purged, as a duration such as `336h`.
 *
 * [pollInterval]: how long an idle worker waits before looking for due jobs again, as a duration such as `1s`.
 */
@Serializable
data class JobsConfig(val workers: Int, val retention: String, val pollInterval: String) {
    val retentionDuration: Duration get() = Duration.parse(retention)
    val pollIntervalDuration: Duration get() = Duration.parse(pollInterval)

    init {
        require(workers >= 0) { "jobs.workers must be 0 or more" }
        require(retentionDuration.isPositive()) { "jobs.retention must be positive" }
        require(pollIntervalDuration.isPositive()) { "jobs.pollInterval must be positive" }
    }
}
