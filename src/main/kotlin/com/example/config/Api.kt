package com.example.config

import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.generated.api.controllers.TodoListsController.Companion.todoListsRoutes
import com.example.generated.api.controllers.TodoListsTodosController.Companion.todoListsTodosRoutes
import com.example.generated.api.controllers.TodosController.Companion.todosRoutes
import com.example.todo.api.TodoController
import com.example.todolist.api.TodoListController
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.config.property
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.doublereceive.DoubleReceive
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.koin.ktor.ext.inject

private const val API_BASE_PATH = "/api/v1"

/** The API routes, with the body limit from `server.maxBodyBytes`. */
fun Route.apiRoutes() = apiRoutes(maxBodyBytes = application.property<Long>("server.maxBodyBytes"))

/** The API routes under [API_BASE_PATH]. A request body over [maxBodyBytes] is a 413. */
fun Route.apiRoutes(maxBodyBytes: Long) {
    require(maxBodyBytes > 0) { "SERVER_MAX_BODY_BYTES must be positive, got $maxBodyBytes" }
    val todoController by inject<TodoController>()
    val todoListController by inject<TodoListController>()

    authenticate("auth-session") {
        route(API_BASE_PATH) {
            install(RequestBodyLimit) { bodyLimit { maxBodyBytes } }
            install(DoubleReceive)
            install(ContractValidation) { basePath = API_BASE_PATH }

            todosRoutes(todoController)
            todoListsRoutes(todoListController)
            todoListsTodosRoutes(todoListController)

            // Anything the routes above don't match, after the session check: an unauthenticated caller gets the
            // same 401 whatever the path or method, and learns nothing about the routes.
            route("{...}") {
                handle { call.respondUnmatched() }
            }
        }
    }
}

/** A 405 with an `Allow` header when another method matches the path, otherwise a 404, both as Problem Details. */
private fun ApplicationCall.respondUnmatched(): Nothing {
    val path = request.path()
    val allowed = allowedMethods(path)
    if (allowed.isEmpty()) {
        throw ProblemDetailsException(
            type = ProblemDetailsDefaults.NotFound.TYPE,
            statusCode = HttpStatusCode.NotFound,
            message = "No route for ${request.httpMethod.value} $path",
        )
    }
    response.headers.append(HttpHeaders.Allow, allowed.joinToString(", ") { it.value })
    throw ProblemDetailsException(
        type = ProblemDetailsDefaults.BadRequest.TYPE,
        statusCode = HttpStatusCode.MethodNotAllowed,
        message = "${request.httpMethod.value} isn't allowed on $path",
    )
}

/**
 * The methods of every route whose path matches [path], from the routing tree. Routing treats a trailing slash as
 * part of the path, so `/todo-lists/` matches no route, not `/todo-lists`'s.
 */
private fun ApplicationCall.allowedMethods(path: String): List<HttpMethod> {
    if (path.length > 1 && path.endsWith('/')) return emptyList()
    val segments = path.split('/').filter { it.isNotEmpty() }
    return application.plugin(RoutingRoot).getAllRoutes().mapNotNull { node ->
        val selectors = generateSequence(node) { it.parent }.map { it.selector }.toList().asReversed()
        val method = selectors.filterIsInstance<HttpMethodRouteSelector>().singleOrNull()?.method
        val pattern = selectors.filter {
            it is PathSegmentConstantRouteSelector || it is PathSegmentParameterRouteSelector ||
                it is PathSegmentTailcardRouteSelector
        }
        method?.takeIf { pattern.matches(segments) }
    }.distinct()
}

/** Whether these path selectors match [segments] exactly. Tailcard routes (the fallback above) never match. */
private fun List<RouteSelector>.matches(segments: List<String>): Boolean =
    size == segments.size && zip(segments).all { (selector, segment) ->
        when (selector) {
            is PathSegmentConstantRouteSelector -> selector.value == segment
            is PathSegmentParameterRouteSelector -> true
            else -> false
        }
    }
