package com.example.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class JobsConfigTest : FunSpec({
    test("defaults keep dead jobs 14 days and poll every second") {
        val config = JobsConfig()
        config.retentionDuration shouldBe 14.days
        config.pollIntervalDuration shouldBe 1.seconds
    }

    test("durations parse as written in the environment") {
        val config = JobsConfig(retention = "72h", pollInterval = "500ms")
        config.retentionDuration shouldBe 3.days
        config.pollIntervalDuration shouldBe 0.5.seconds
        JobsConfig(retention = "90m").retentionDuration shouldBe 90.minutes
    }

    test("a negative worker count, a zero duration or a malformed one is refused") {
        shouldThrow<IllegalArgumentException> { JobsConfig(workers = -1) }
        shouldThrow<IllegalArgumentException> { JobsConfig(retention = "0s") }
        shouldThrow<IllegalArgumentException> { JobsConfig(pollInterval = "soon") }
    }
})
