package com.example.core.jobs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.random.Random
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A [Random] whose nextDouble is always [value]. */
private class Fixed(private val value: Double) : Random() {
    override fun nextBits(bitCount: Int): Int = 0
    override fun nextDouble(): Double = value
}

class BackoffTest : FunSpec({
    test("doubles per attempt, scaled by 50 to 100 percent") {
        backoff(1, Fixed(1.0)) shouldBe 2.seconds
        backoff(1, Fixed(0.0)) shouldBe 1.seconds
        backoff(3, Fixed(1.0)) shouldBe 8.seconds
    }

    test("is at most an hour") {
        backoff(12, Fixed(1.0)) shouldBe 1.hours
        backoff(100, Fixed(1.0)) shouldBe 1.hours
        backoff(100, Fixed(0.0)) shouldBe 30.minutes
    }

    test("a loop's wait after failed claims doubles up to 30 seconds") {
        generateSequence(1.seconds, ::nextClaimWait).take(7).toList() shouldBe
            listOf(1, 2, 4, 8, 16, 30, 30).map { it.seconds }
    }
})
