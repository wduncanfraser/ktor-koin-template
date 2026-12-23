package com.example.config

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import kotlinx.serialization.json.Json

/**
 * The JSON of request and response bodies. Use it to encode a body by hand, such as the response an idempotency key
 * stores, so it matches what content negotiation sends.
 */
val ApiJson = Json { ignoreUnknownKeys = true }

/**
 * Request and response bodies are JSON. Parsing is strict (a string field must be a JSON string), and unknown fields
 * are ignored so older servers accept newer clients.
 */
fun Application.configureSerialization() {
    install(ContentNegotiation) {
        json(ApiJson)
    }
}
