package com.example.config

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.config.property
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

private val ALLOWED_METHODS =
    listOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Post, HttpMethod.Put, HttpMethod.Delete)
private val ALLOWED_HEADERS = listOf(HttpHeaders.ContentType, HttpHeaders.Authorization)

fun Application.configureCors() {
    val corsConfig: CorsConfig = property("cors")
    configureCors(corsConfig)
}

fun Application.configureCors(corsConfig: CorsConfig) {
    val hosts = corsConfig.allowedHosts.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    require(hosts.none { '*' in it }) { "CORS_ALLOWEDHOSTS must name each host, got ${corsConfig.allowedHosts}" }
    install(Cors) {
        origins = hosts.flatMap { listOf("http://$it", "https://$it") }.toSet()
    }
}

class CorsPluginConfig {
    /** The origins allowed to call the API, e.g. `https://app.example.com`. */
    var origins: Set<String> = emptySet()
}

/**
 * CORS for the configured origins, with credentials: the session is a cookie, so a cross-origin call can't
 * authenticate without them. A request from any other origin is served without CORS headers rather than refused:
 * the browser enforces CORS, and a non-browser client that sends `Origin` isn't turned away. Preflights are answered
 * here, before routing, so they never meet the session check.
 *
 * Ktor's own CORS plugin answers a disallowed origin with a 403, which is why it isn't used.
 */
val Cors = createApplicationPlugin("Cors", ::CorsPluginConfig) {
    val origins = pluginConfig.origins
    val methods = ALLOWED_METHODS.joinToString(", ") { it.value }
    val headers = ALLOWED_HEADERS.joinToString(", ")

    onCall { call ->
        val origin = call.request.headers[HttpHeaders.Origin]
        val preflight = call.request.httpMethod == HttpMethod.Options &&
            call.request.headers.contains(HttpHeaders.AccessControlRequestMethod)
        call.response.header(HttpHeaders.Vary, HttpHeaders.Origin)
        if (origin != null && origin in origins) {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, origin)
            call.response.header(HttpHeaders.AccessControlAllowCredentials, "true")
            if (preflight) {
                call.response.header(HttpHeaders.AccessControlAllowMethods, methods)
                call.response.header(HttpHeaders.AccessControlAllowHeaders, headers)
            }
        }
        if (origin != null && preflight) {
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

@Serializable
data class CorsConfig(val allowedHosts: String = "")
