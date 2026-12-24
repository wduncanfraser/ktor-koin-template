package com.example.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun config(acquireTimeout: String = "5s", statementTimeout: String = "30s") = DatabaseConfig(
    url = "r2dbc:postgresql://localhost:5432/todo",
    user = "todo",
    password = "todo",
    poolSize = 1,
    acquireTimeout = acquireTimeout,
    statementTimeout = statementTimeout,
)

class DatabaseConfigTest : FunSpec({
    test("durations parse as written in the environment") {
        config(acquireTimeout = "500ms").acquireTimeoutDuration shouldBe 500.milliseconds
        config(statementTimeout = "2m").statementTimeoutDuration shouldBe 120.seconds
    }

    test("a zero duration or a malformed one is refused") {
        shouldThrow<IllegalArgumentException> { config(acquireTimeout = "0s") }
        shouldThrow<IllegalArgumentException> { config(statementTimeout = "never") }
    }
})
