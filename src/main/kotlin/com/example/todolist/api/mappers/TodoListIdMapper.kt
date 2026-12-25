package com.example.todolist.api.mappers

import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.parseCanonicalUuid
import com.example.core.api.exceptions.ProblemDetailsException
import com.example.core.api.extensions.todoListNotFoundMessage
import io.ktor.http.HttpStatusCode
import java.util.UUID

object TodoListIdMapper {
    /** A malformed id can't name an existing resource, so it's the same 404 as an unknown one. */
    fun toDomain(listId: String): UUID = parseCanonicalUuid(listId)
        ?: throw ProblemDetailsException(
            type = ProblemDetailsDefaults.NotFound.TYPE,
            statusCode = HttpStatusCode.NotFound,
            message = todoListNotFoundMessage(listId),
            cause = null,
        )
}
