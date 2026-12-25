package com.example.core.authorization

import com.example.core.jobs.JobError
import com.example.core.jobs.JobHandler
import com.example.core.jobs.JobKind
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.mapError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/**
 * Deletes every tuple involving a destroyed resource ([AuthorizationService.deleteAllTuplesFor]). Services enqueue
 * it in the transaction that deletes the row, so the row and its cleanup commit together, and the OpenFGA calls run
 * after commit, retried until they succeed. Until then the leftover tuples are harmless: listings only return
 * resources whose rows exist, and a request for a deleted one passes its check but finds no row, so it's a 404
 * (adding a todo to a deleted list fails on the list's foreign key, also a 404).
 */
class DeleteTuplesJobHandler(private val authorizationService: AuthorizationService) : JobHandler {
    override val kind = KIND

    override suspend fun handle(payload: JsonObject): Result<Unit, JobError> {
        val decoded = Json.decodeFromJsonElement<Payload>(payload)
        val type = AuthorizationResourceType.ofModelName(decoded.type)
            ?: return Err(JobError("unknown resource type ${decoded.type}"))
        return authorizationService.deleteAllTuplesFor(type, UUID.fromString(decoded.id))
            .mapError { error ->
                val cause = (error as? AuthorizationError.WriteFailed)?.t
                    ?: (error as? AuthorizationError.CheckFailed)?.t
                JobError("couldn't delete the tuples: $error", cause)
            }
    }

    /**
     * `{"type":"<type>","id":"<uuid>"}`: the resource's type, as named in the authorization model, and its id. That's
     * all a deletion needs, so it's the same for every resource type.
     */
    @Serializable
    private data class Payload(val type: String, val id: String)

    companion object {
        /**
         * 100 attempts: with the one-hour backoff cap, the job keeps retrying for about 2–4 days, so it outlasts a
         * long OpenFGA outage. It's idempotent and cheap, so retrying costs little.
         */
        val KIND = JobKind("authorization.delete_tuples", maxAttempts = 100)

        /** The payload of a job deleting [resource]'s tuples. */
        fun payload(resource: AuthorizationResource): JsonObject =
            Json.encodeToJsonElement(Payload(resource.type.modelName, resource.id.toString())).jsonObject
    }
}
