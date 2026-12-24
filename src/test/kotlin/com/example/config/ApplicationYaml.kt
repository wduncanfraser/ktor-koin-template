package com.example.config

import io.kotest.core.spec.style.FunSpec
import io.ktor.server.config.ApplicationConfig
import io.ktor.server.config.yaml.YamlConfigLoader

/** The variables `application.yaml` has no default for. */
private val REQUIRED = mapOf(
    "AUTHENTICATION_OAUTH_CLIENTID" to "x",
    "AUTHENTICATION_OAUTH_CLIENTSECRET" to "x",
    "AUTHENTICATION_SESSIONSIGNINGKEY" to "01".repeat(AuthenticationConfig.MIN_SIGNING_KEY_BYTES),
)

/**
 * Sets the variables `application.yaml` requires for the spec's tests, as system properties (Ktor reads those as well
 * as the environment), so [applicationYaml] loads it with its defaults.
 */
fun FunSpec.withApplicationYamlRequirements() {
    beforeSpec { REQUIRED.forEach { (name, value) -> System.setProperty(name, value) } }
    afterSpec { REQUIRED.keys.forEach { name -> System.clearProperty(name) } }
}

/** `application.yaml`, the only place config defaults live. */
fun applicationYaml(): ApplicationConfig = checkNotNull(YamlConfigLoader().load("application.yaml"))
