package com.example.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.server.config.getAs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class IdempotencyConfigTest : FunSpec({
    withApplicationYamlRequirements()

    test("keys are remembered for a day by default") {
        applicationYaml().property("idempotency").getAs<IdempotencyConfig>().ttlDuration shouldBe 24.hours
    }

    test("the TTL parses as written in the environment") {
        IdempotencyConfig(ttl = "90m").ttlDuration shouldBe 90.minutes
    }

    test("a zero or malformed TTL is refused") {
        shouldThrow<IllegalArgumentException> { IdempotencyConfig(ttl = "0s") }
        shouldThrow<IllegalArgumentException> { IdempotencyConfig(ttl = "a day") }
    }
})
