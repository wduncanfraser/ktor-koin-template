package com.example

import com.example.config.apiRoutes
import com.example.config.configureCors
import com.example.config.configureJobs
import com.example.config.configureKoin
import com.example.config.configureMonitoring
import com.example.config.configureSecurity
import com.example.config.configureSerialization
import com.example.config.configureStatusPages
import com.example.config.configureTracing
import com.example.config.warmupDatabase
import io.ktor.server.application.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.routing.*
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // A module that fails partway, such as on invalid config, leaves behind the threads started before it (health
    // checks, metrics), which would keep the JVM running without a server. Exit instead, so the failure is seen.
    runCatching { EngineMain.main(args) }.onFailure { cause ->
        LoggerFactory.getLogger("com.example.Application").error("The service failed to start", cause)
        exitProcess(1)
    }
}

fun Application.module() {
    configureSerialization()
    configureCors()
    configureKoin()
    // Install tracing before other logging/telemetry plugins so their work is captured in the span.
    configureTracing()
    configureMonitoring()
    configureSecurity()

    install(StatusPages) {
        configureStatusPages()
    }

    // Warmup the database
    warmupDatabase()
    configureJobs()

    routing {
        swaggerUI(path = "swagger", swaggerFile = "openapi/todo.yaml")
        apiRoutes()
    }
}
