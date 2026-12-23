package com.example.core.authorization

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Records [deleteAllTuplesFor] calls; nothing else is used. */
private class RecordingAuthorizationService : AuthorizationService {
    val deleted = mutableListOf<Pair<AuthorizationResourceType, UUID>>()

    override suspend fun check(
        userId: String,
        permission: Permission,
        resource: AuthorizationResource,
    ): Result<Unit, AuthorizationError> = error("unused")

    override suspend fun listResourceIds(
        userId: String,
        permission: Permission,
        resourceType: AuthorizationResourceType,
    ): Result<List<UUID>, AuthorizationError> = error("unused")

    override suspend fun deleteAllTuplesFor(
        type: AuthorizationResourceType,
        id: UUID,
    ): Result<Unit, AuthorizationError> {
        deleted += type to id
        return Ok(Unit)
    }

    override suspend fun writeTuples(tuples: List<AuthorizationTuple>): Result<Unit, AuthorizationError> =
        error("unused")

    override suspend fun deleteTuples(tuples: List<AuthorizationTuple>): Result<Unit, AuthorizationError> =
        error("unused")
}

class DeleteTuplesJobHandlerTest : FunSpec({
    val id = UUID.randomUUID()

    test("the payload is the resource's model type and id, whatever the resource") {
        DeleteTuplesJobHandler.payload(AuthorizationResource.TodoList(id)) shouldBe
            buildJsonObject { put("type", "todo_list"); put("id", id.toString()) }
        DeleteTuplesJobHandler.payload(AuthorizationResource.Todo(id, UUID.randomUUID())) shouldBe
            buildJsonObject { put("type", "todo"); put("id", id.toString()) }
    }

    test("a job deletes the tuples of the type and id in its payload") {
        val authorization = RecordingAuthorizationService()
        val handler = DeleteTuplesJobHandler(authorization)

        handler.handle(DeleteTuplesJobHandler.payload(AuthorizationResource.Todo(id, UUID.randomUUID()))).isOk shouldBe
            true

        authorization.deleted shouldBe listOf(AuthorizationResourceType.Todo to id)
    }

    test("a payload naming a type the model doesn't have fails the job") {
        val authorization = RecordingAuthorizationService()
        val payload = buildJsonObject { put("type", JsonPrimitive("widget")); put("id", id.toString()) }

        DeleteTuplesJobHandler(authorization).handle(payload).isErr shouldBe true
        authorization.deleted shouldBe emptyList()
    }
})
