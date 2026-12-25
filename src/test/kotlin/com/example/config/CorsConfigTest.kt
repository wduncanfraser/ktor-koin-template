package com.example.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CorsConfigTest : FunSpec({
    withApplicationYamlRequirements()

    test("no origin is allowed unless CORS_ALLOWEDORIGINS is set") {
        applicationYaml().property("cors.allowedOrigins").getString() shouldBe ""
    }
})
