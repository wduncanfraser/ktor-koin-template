package com.example.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.server.config.getAs
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class JobsConfigTest : FunSpec({
    withApplicationYamlRequirements()

    fun config(workers: Int = 2, retention: String = "336h", pollInterval: String = "1s") =
        JobsConfig(workers = workers, retention = retention, pollInterval = pollInterval)

    test("by default eight workers run, dead jobs are kept 14 days, and idle workers poll every second") {
        val config = applicationYaml().property("jobs").getAs<JobsConfig>()
        config.workers shouldBe 8
        config.retentionDuration shouldBe 14.days
        config.pollIntervalDuration shouldBe 1.seconds
    }

    test("durations parse as written in the environment") {
        val config = config(retention = "72h", pollInterval = "500ms")
        config.retentionDuration shouldBe 3.days
        config.pollIntervalDuration shouldBe 0.5.seconds
        config(retention = "90m").retentionDuration shouldBe 90.minutes
    }

    test("a negative worker count, a zero duration or a malformed one is refused") {
        shouldThrow<IllegalArgumentException> { config(workers = -1) }
        shouldThrow<IllegalArgumentException> { config(retention = "0s") }
        shouldThrow<IllegalArgumentException> { config(pollInterval = "soon") }
    }
})
