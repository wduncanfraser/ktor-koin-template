package com.example.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ServerConfigTest : FunSpec({
    withApplicationYamlRequirements()

    test("the management port defaults to 9090") {
        applicationYaml().property("server.managementPort").getString() shouldBe "9090"
    }

    test("a request body defaults to at most 1 MiB") {
        applicationYaml().property("server.maxBodyBytes").getString() shouldBe "1048576"
    }
})
