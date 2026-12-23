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

fun main(args: Array<String>) {
    EngineMain.main(args)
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
