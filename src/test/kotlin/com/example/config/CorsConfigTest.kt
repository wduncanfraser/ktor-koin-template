package com.example.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.server.config.yaml.YamlConfigLoader

private val REQUIRED = listOf("AUTHENTICATION_OAUTH_CLIENTID", "AUTHENTICATION_OAUTH_CLIENTSECRET")

class CorsConfigTest : FunSpec({
    // application.yaml requires these; Ktor reads system properties as well as the environment.
    beforeSpec { REQUIRED.forEach { name -> System.setProperty(name, "x") } }
    afterSpec { REQUIRED.forEach { name -> System.clearProperty(name) } }

    test("no origin is allowed unless CORS_ALLOWEDHOSTS is set") {
        val config = checkNotNull(YamlConfigLoader().load("application.yaml"))
        config.property("cors.allowedHosts").getString() shouldBe ""
    }
})
