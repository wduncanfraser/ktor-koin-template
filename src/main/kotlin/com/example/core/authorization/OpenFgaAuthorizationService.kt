package com.example.core.authorization

import com.example.config.OpenFgaConfig
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onErr
import dev.openfga.sdk.api.client.ApiClient
import dev.openfga.sdk.api.client.OpenFgaClient
import dev.openfga.sdk.api.client.model.ClientCheckRequest
import dev.openfga.sdk.api.client.model.ClientListObjectsRequest
import dev.openfga.sdk.api.client.model.ClientReadRequest
import dev.openfga.sdk.api.client.model.ClientTupleKey
import dev.openfga.sdk.api.client.model.ClientTupleKeyWithoutCondition
import dev.openfga.sdk.api.client.model.ClientWriteRequest
import dev.openfga.sdk.api.client.model.ClientWriteStatus
import dev.openfga.sdk.api.configuration.ClientCheckOptions
import dev.openfga.sdk.api.configuration.ClientConfiguration
import dev.openfga.sdk.api.configuration.ClientListObjectsOptions
import dev.openfga.sdk.api.configuration.ClientListStoresOptions
import dev.openfga.sdk.api.configuration.ClientReadOptions
import dev.openfga.sdk.api.configuration.ClientWriteOptions
import dev.openfga.sdk.api.model.WriteRequestDeletes
import dev.openfga.sdk.errors.ApiException
import dev.openfga.sdk.errors.FgaInvalidParameterException
import dev.openfga.sdk.errors.FgaValidationError
import io.github.oshai.kotlinlogging.KotlinLogging
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.TextMapPropagator
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.http.HttpRequest
import java.util.UUID
import java.util.function.Consumer
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

// OpenFGA caps a single Write request at OPENFGA_MAX_TUPLES_PER_WRITE tuples (default 100). A bulk
// cleanup can exceed that, so deletes are chunked at this size (see [deleteKeysChunked]).
private const val MAX_TUPLES_PER_WRITE = 100

/** How long connecting to OpenFGA, and each call to it, may take. */
private val OPENFGA_CONNECT_TIMEOUT = 5.seconds
private val OPENFGA_CALL_TIMEOUT = 10.seconds

/**
 * [AuthorizationService] backed by a real OpenFGA store. [check] evaluates the requested
 * [Permission.relation] (e.g. `can_read`/`can_write`/`can_delete`) as computed by the model in
 * `fga/authorization-model.fga` from the tuples assigned via [writeTuples]/[deleteTuples].
 *
 * The store id and latest authorization model are resolved on first use rather than at startup, so the service
 * starts while OpenFGA is down or not yet provisioned; `/health/ready` reports it unready until they resolve (see
 * [ping]). A failed resolution fails that call and is retried by the next one. Once resolved, the store and model
 * are kept, so requests never re-resolve them: provisioning a new model version takes effect at the next start.
 */
class OpenFgaAuthorizationService(
    openFgaConfig: OpenFgaConfig,
    private val tracer: Tracer,
    propagator: TextMapPropagator,
) : AuthorizationService {
    private val clientConfig = ClientConfiguration()
        .apiUrl(openFgaConfig.apiUrl)
        .connectTimeout(OPENFGA_CONNECT_TIMEOUT.toJavaDuration())
        .readTimeout(OPENFGA_CALL_TIMEOUT.toJavaDuration())
        // No retries, so a call takes at most the one timeout: a failure fails the request, and a job retries through
        // the queue. The SDK would otherwise retry timeouts, 429s and 5xx, each with its own timeout.
        .maxRetries(0)

    // Every request carries the trace context, so OpenFGA's own spans can join the caller's trace.
    private val client =
        OpenFgaClient(clientConfig, ApiClient().setRequestInterceptor(traceContextInjector(propagator)))
    private val model = PinnedModel(openFgaConfig, clientConfig, client)

    /** The pinned authorization model's id, resolving it (and the store) first if this is the first use. */
    private suspend fun authorizationModelId(): String = model.resolved().id

    /**
     * Throws unless OpenFGA answers with the store and model resolved: what the `openfga` health check runs. It
     * resolves them if they aren't yet.
     */
    suspend fun ping() {
        authorizationModelId()
        client.readLatestAuthorizationModel().await()
    }

    override suspend fun check(
        userId: String,
        permission: Permission,
        resource: AuthorizationResource,
    ): Result<Unit, AuthorizationError> = traceOperation("openfga.check", resource.toFgaObject(), permission.relation) {
        try {
            if (checkFga(userId, permission, resource)) {
                Ok(Unit)
            } else if (permission == Permission.Common.CAN_READ) {
                // The requested permission itself was "can view" and it was denied — no fallback
                // check can tell us more than that the user has no access at all.
                Err(AuthorizationError.NotFound)
            } else if (checkFga(userId, Permission.Common.CAN_READ, resource)) {
                // Denied the specific permission, but a second check shows they can view the
                // resource — they know it exists and are just missing this one permission.
                Err(AuthorizationError.Forbidden(resource, permission))
            } else {
                // Can't view it either: no access at all, not just missing this one permission.
                Err(AuthorizationError.NotFound)
            }
        } catch (e: ApiException) {
            logger.error(e) { "OpenFGA check failed for ${resource.toFgaObject()}" }
            Err(AuthorizationError.CheckFailed(e))
        } catch (e: FgaInvalidParameterException) {
            logger.error(e) { "OpenFGA check failed for ${resource.toFgaObject()}" }
            Err(AuthorizationError.CheckFailed(e))
        } catch (e: FgaValidationError) {
            logger.error(e) { "OpenFGA check failed for ${resource.toFgaObject()}" }
            Err(AuthorizationError.CheckFailed(e))
        }
    }

    // Every `user:$userId` here (and in the tuple-key mappers below) trusts [userId] to be a valid
    // OpenFGA object id: no whitespace, `:`, or `#`. It's the OAuth subject (a Discord snowflake —
    // safe). If the auth provider ever yields richer subjects, sanitize/encode them before this
    // point, or the resulting tuples are malformed and OpenFGA rejects them.
    private suspend fun checkFga(userId: String, permission: Permission, resource: AuthorizationResource): Boolean {
        val request = ClientCheckRequest()
            .user("user:$userId")
            .relation(permission.relation)
            ._object(resource.toFgaObject())
        val options = ClientCheckOptions().authorizationModelId(authorizationModelId())
        return client.check(request, options).await().allowed == true
    }

    /**
     * Backed by OpenFGA's non-streamed ListObjects call, which returns a server-capped result set
     * (commonly ~1000 objects) — fine for this template's scale, but not how a production service
     * should do this once a user's accessible set is large relative to that cap. A production
     * implementation should instead maintain its own denormalized "who can see what" index — e.g. a
     * DB join table — kept in sync by consuming OpenFGA's tuple-change feed (`/changes`), and
     * intersect that index with the normal DB query at read time rather than calling ListObjects
     * live per request.
     */
    override suspend fun listResourceIds(
        userId: String,
        permission: Permission,
        resourceType: AuthorizationResourceType,
    ): Result<List<UUID>, AuthorizationError> =
        traceOperation("openfga.listObjects", resourceType.toFgaType(), permission.relation) {
        val request = ClientListObjectsRequest()
            .user("user:$userId")
            .relation(permission.relation)
            .type(resourceType.toFgaType())
        val options = ClientListObjectsOptions().authorizationModelId(authorizationModelId())
        try {
            val objects = client.listObjects(request, options).await().objects
            Ok(objects.map { UUID.fromString(it.substringAfter(':')) })
        } catch (e: ApiException) {
            logger.error(e) { "OpenFGA listObjects failed for ${resourceType.toFgaType()}" }
            Err(AuthorizationError.CheckFailed(e))
        } catch (e: FgaInvalidParameterException) {
            logger.error(e) { "OpenFGA listObjects failed for ${resourceType.toFgaType()}" }
            Err(AuthorizationError.CheckFailed(e))
        } catch (e: FgaValidationError) {
            logger.error(e) { "OpenFGA listObjects failed for ${resourceType.toFgaType()}" }
            Err(AuthorizationError.CheckFailed(e))
        }
    }

    override suspend fun writeTuples(
        tuples: List<AuthorizationTuple>
    ): Result<Unit, AuthorizationError> = traceOperation("openfga.writeTuples") {
        val keys = tuples.map { it.toClientTupleKey() }
        val request = ClientWriteRequest().writes(keys)
        val options = ClientWriteOptions().authorizationModelId(authorizationModelId())
        try {
            client.write(request, options).await()
            Ok(Unit)
        } catch (e: ApiException) {
            logger.error(e) { "OpenFGA writeTuples failed" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: FgaInvalidParameterException) {
            logger.error(e) { "OpenFGA writeTuples failed" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: FgaValidationError) {
            logger.error(e) { "OpenFGA writeTuples failed" }
            Err(AuthorizationError.WriteFailed(e))
        }
    }

    override suspend fun deleteTuples(
        tuples: List<AuthorizationTuple>,
    ): Result<Unit, AuthorizationError> = traceOperation("openfga.deleteTuples") {
        val keys = tuples.map { it.toClientTupleKeyWithoutCondition() }
        val request = ClientWriteRequest().deletes(keys)
        val options = ClientWriteOptions().authorizationModelId(authorizationModelId())
        try {
            client.write(request, options).await()
            Ok(Unit)
        } catch (e: ApiException) {
            logger.error(e) { "OpenFGA deleteTuples failed" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: FgaInvalidParameterException) {
            logger.error(e) { "OpenFGA deleteTuples failed" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: FgaValidationError) {
            logger.error(e) { "OpenFGA deleteTuples failed" }
            Err(AuthorizationError.WriteFailed(e))
        }
    }

    /**
     * Not atomic: enumerates via Read then deletes via Write, chunked at OpenFGA's
     * 100-tuple/request cap (see [deleteKeysChunked]). A partial failure past a chunk boundary leaves
     * the resource half-cleaned until it's retried; it's idempotent, and [DeleteTuplesJobHandler] retries it.
     */
    override suspend fun deleteAllTuplesFor(
        type: AuthorizationResourceType,
        id: UUID,
    ): Result<Unit, AuthorizationError> = traceOperation("openfga.deleteAllTuplesFor", fgaObject(type, id)) {
        val resource = fgaObject(type, id)
        try {
            // Phase 1: links pointing AT the resource from other resources (e.g. its todos' parent_list),
            // derived from the model — the large, possibly multi-chunk set, and none of it grants anyone
            // access to the resource itself.
            model.resolved().childLinks[type.toFgaType()].orEmpty().forEach { link ->
                val query = ReadQuery("${link.objectType}:", user = link.user(resource), relation = link.relation)
                deleteKeysChunked(readAllKeys(query))
            }
            // Phase 2: relations held directly ON the resource (owner/editor/viewer) — reached only
            // if phase 1 fully succeeded, so a partial failure never strips the caller's own grant
            // before its dependents are cleaned up. See [AuthorizationService.deleteAllTuplesFor].
            deleteKeysChunked(readAllKeys(ReadQuery(objectRef = resource)))
            Ok(Unit)
        } catch (e: ApiException) {
            logger.error(e) { "OpenFGA deleteAllTuplesFor failed for $resource" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: FgaInvalidParameterException) {
            logger.error(e) { "OpenFGA deleteAllTuplesFor failed for $resource" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: FgaValidationError) {
            logger.error(e) { "OpenFGA deleteAllTuplesFor failed for $resource" }
            Err(AuthorizationError.WriteFailed(e))
        } catch (e: ChunkedDeleteFailedException) {
            logger.error(e) { "OpenFGA deleteAllTuplesFor failed for $resource" }
            Err(AuthorizationError.WriteFailed(e))
        }
    }

    /**
     * Reads every tuple matching [query], following continuation tokens, and maps each to a delete
     * key. Throws the OpenFGA SDK exceptions; [deleteAllTuplesFor] maps them to [AuthorizationError].
     */
    private suspend fun readAllKeys(query: ReadQuery): List<ClientTupleKeyWithoutCondition> {
        authorizationModelId() // resolves the store the read is addressed to
        val request = ClientReadRequest()._object(query.objectRef)
        query.user?.let { request.user(it) }
        query.relation?.let { request.relation(it) }
        val keys = mutableListOf<ClientTupleKeyWithoutCondition>()
        var token: String? = null
        do {
            val options = ClientReadOptions().apply { token?.let { continuationToken(it) } }
            val response = client.read(request, options).await()
            response.tuples.forEach { tuple ->
                val key = tuple.key
                keys.add(
                    ClientTupleKeyWithoutCondition()
                        .user(key.user)
                        .relation(key.relation)
                        ._object(key.getObject()),
                )
            }
            token = response.continuationToken.takeIf { it.isNotBlank() }
        } while (token != null)
        return keys
    }

    /**
     * Deletes [keys] non-transactionally in chunks of [MAX_TUPLES_PER_WRITE] (OpenFGA caps a single
     * Write at that many tuples), ignoring already-missing tuples so a retry after a partial failure
     * converges. Throws the OpenFGA SDK exceptions, or [ChunkedDeleteFailedException] if any chunk
     * failed; the caller maps them to [AuthorizationError].
     *
     * With transactions off, the SDK does not throw when a chunk fails (except for authentication
     * errors): it marks that chunk's tuples `FAILURE` in an otherwise normal response. That response
     * must be checked, or a failed chunk reads as success.
     */
    private suspend fun deleteKeysChunked(keys: List<ClientTupleKeyWithoutCondition>) {
        if (keys.isEmpty()) return
        val options = ClientWriteOptions()
            .authorizationModelId(authorizationModelId())
            .transactions(false)
            .transactionChunkSize(MAX_TUPLES_PER_WRITE)
            .onMissing(WriteRequestDeletes.OnMissingEnum.IGNORE)
        val response = client.write(ClientWriteRequest().deletes(keys), options).await()
        val failures = response.deletes.filter { it.status == ClientWriteStatus.FAILURE }
        if (failures.isNotEmpty()) {
            throw ChunkedDeleteFailedException(
                "${failures.size} of ${keys.size} OpenFGA tuple deletes failed",
                failures.first().error,
            )
        }
    }

    /**
     * Wraps an OpenFGA operation in a CLIENT span. The OpenFGA SDK uses its own HTTP client and is
     * not auto-instrumented, so these spans are created by hand. [asContextElement] makes the span
     * current across the suspend [block] so any nested work parents under it. Only infrastructure
     * failures ([AuthorizationError.CheckFailed]/[AuthorizationError.WriteFailed]) mark the span
     * errored — [AuthorizationError.NotFound]/[AuthorizationError.Forbidden] are normal permission
     * outcomes, not span errors.
     */
    private suspend fun <T> traceOperation(
        spanName: String,
        objectRef: String? = null,
        relation: String? = null,
        block: suspend () -> Result<T, AuthorizationError>,
    ): Result<T, AuthorizationError> {
        val span = tracer.spanBuilder(spanName)
            .setSpanKind(SpanKind.CLIENT)
            .setAttribute("rpc.system", "openfga")
            .apply {
                objectRef?.let { setAttribute("openfga.object", it) }
                relation?.let { setAttribute("openfga.relation", it) }
            }
            .startSpan()
        return try {
            withContext(span.asContextElement()) { block() }.onErr { error ->
                val cause = (error as? AuthorizationError.CheckFailed)?.t
                    ?: (error as? AuthorizationError.WriteFailed)?.t
                if (cause != null) {
                    span.setStatus(StatusCode.ERROR)
                    span.recordException(cause)
                }
            }
        } finally {
            span.end()
        }
    }

}

/**
 * The store and latest authorization model, resolved once on first use and kept. Resolution sets the store on
 * [clientConfig], so [client] addresses it from then on. A failed resolution throws and is retried by the next call.
 */
private class PinnedModel(
    private val config: OpenFgaConfig,
    private val clientConfig: ClientConfiguration,
    private val client: OpenFgaClient,
) {
    private val resolution = Mutex()

    @Volatile
    private var resolved: ResolvedModel? = null

    suspend fun resolved(): ResolvedModel =
        resolved ?: resolution.withLock { resolved ?: resolve().also { resolved = it } }

    private suspend fun resolve(): ResolvedModel {
        // Prefer an explicitly configured store id; store names are not unique, so resolving by name is only a
        // dev/test convenience. See OpenFgaConfig.storeId.
        val storeId = config.storeId?.takeIf { it.isNotBlank() } ?: storeIdByName()
        clientConfig.storeId(storeId)
        val model = client.readLatestAuthorizationModel().await().authorizationModel
            ?: error("OpenFGA store '${config.storeName}' has no authorization model — run provisioning")
        return ResolvedModel(model.id, childLinks(model))
    }

    /** The id of the one store named [OpenFgaConfig.storeName]. None, or more than one, is a configuration error. */
    private suspend fun storeIdByName(): String {
        val name = config.storeName
        val matches = client.listStores(ClientListStoresOptions().name(name)).await().stores.filter { it.name == name }
        check(matches.size <= 1) {
            "${matches.size} OpenFGA stores are named '$name'; set OPENFGA_STOREID to choose one"
        }
        return matches.singleOrNull()?.id ?: error("OpenFGA store '$name' not found — run provisioning")
    }
}

/** The pinned model's id, and the [ChildLink]s it declares, keyed by the type they point at. */
private class ResolvedModel(val id: String, val childLinks: Map<String, List<ChildLink>>)

/** Some chunks of a non-transactional OpenFGA delete failed; [cause] is the first chunk's error. */
private class ChunkedDeleteFailedException(message: String, cause: Throwable?) : RuntimeException(message, cause)

/** A single OpenFGA Read filter — an object (full or type-only) with optional user/relation. */
private data class ReadQuery(val objectRef: String, val user: String? = null, val relation: String? = null)

private fun AuthorizationResourceType.toFgaType(): String = modelName

private fun fgaObject(type: AuthorizationResourceType, id: UUID): String = "${type.toFgaType()}:$id"

private fun AuthorizationResource.toFgaObject(): String = fgaObject(type, id)

// ResourceRelation direction is not symmetric with UserRelation: `parent_list` is a relation
// defined ON `type todo` (see fga/authorization-model.fga), pointing to a `todo_list` — so the
// FGA object is the child (todo) and the FGA user is the parent (todo_list), i.e.
// `todo:<child>#parent_list@todo_list:<parent>`. Swapping these produces a tuple the schema
// rejects (this was a real bug once already — see AuthorizationError.WriteFailed handling).
private fun AuthorizationTuple.toClientTupleKey(): ClientTupleKey = when (this) {
    is AuthorizationTuple.UserRelation -> ClientTupleKey()
        .user("user:$userId")
        .relation(relation)
        ._object(resource.toFgaObject())
    is AuthorizationTuple.ResourceRelation -> ClientTupleKey()
        .user(parent.toFgaObject())
        .relation(relation)
        ._object(child.toFgaObject())
}

private fun AuthorizationTuple.toClientTupleKeyWithoutCondition(): ClientTupleKeyWithoutCondition = when (this) {
    is AuthorizationTuple.UserRelation -> ClientTupleKeyWithoutCondition()
        .user("user:$userId")
        .relation(relation)
        ._object(resource.toFgaObject())
    is AuthorizationTuple.ResourceRelation -> ClientTupleKeyWithoutCondition()
        .user(parent.toFgaObject())
        .relation(relation)
        ._object(child.toFgaObject())
}

/**
 * Puts the current trace context (an `openfga.*` span, while one runs) on each OpenFGA request. The SDK builds the
 * request on the calling thread, where the caller's coroutine has made its span current.
 */
internal fun traceContextInjector(propagator: TextMapPropagator) = Consumer<HttpRequest.Builder> { request ->
    propagator.inject(Context.current(), request) { carrier, key, value -> carrier?.setHeader(key, value) }
}
