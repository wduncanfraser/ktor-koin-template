package com.example.todo.api.mappers

import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.parseCanonicalUuid
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.core.api.extensions.todoNotFoundMessage
import io.ktor.http.HttpStatusCode
import java.util.UUID

object TodoIdMapper {
    /** A malformed id can't name an existing resource, so it's the same 404 as an unknown one. */
    fun toDomain(todoId: String): UUID = parseCanonicalUuid(todoId)
        ?: throw ProblemDetailsException(
            type = ProblemDetailsDefaults.NotFound.TYPE,
            statusCode = HttpStatusCode.NotFound,
            message = todoNotFoundMessage(todoId),
            cause = null,
        )
}
