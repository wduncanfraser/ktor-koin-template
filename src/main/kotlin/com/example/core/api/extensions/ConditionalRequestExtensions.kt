package com.example.core.api.extensions

import com.example.core.api.EntityTags
import com.example.core.api.ProblemDetailsDefaults
import com.example.core.api.exceptions.ProblemDetailsException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header

/** Sets the response's `ETag` to the entity tag of [version]. */
fun ApplicationCall.setETag(version: Long) = response.header(HttpHeaders.ETag, EntityTags.of(version))

/** The 412 for a change whose `If-Match` no longer matches the resource's version. */
fun preconditionFailed() = ProblemDetailsException(
    type = ProblemDetailsDefaults.PreconditionFailed.TYPE,
    statusCode = HttpStatusCode.PreconditionFailed,
    message = ProblemDetailsDefaults.PreconditionFailed.MESSAGE,
)
