package com.example.authn

import io.ktor.server.sessions.*
import io.lettuce.core.ExpireArgs
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.Range
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.time.toJavaInstant

/**
 * [SessionStorage] leveraging redis.
 * Sessions are stored with a key of "session:<session-id>". Additionally, all sessions for a given user are stored
 * under the sorted set with a key of `user:<user-id>:sessions`, scored by expiry in epoch milliseconds. Each write
 * drops the expired ones, and the set expires with the user's last session.
 *
 * [redisConnection] is opened on first use, not at startup, so the service starts while Redis is down; a failed
 * attempt is retried by the next use (see [connectedTo]).
 */
@OptIn(ExperimentalLettuceCoroutinesApi::class)
class RedisSessionStorage(
    private val redisConnection: Lazy<StatefulRedisConnection<String, String>>,
) : SessionStorage {
    override suspend fun write(id: String, value: String) {
        val session = Json.decodeFromString<UserSession>(value)
        val expiration = session.expiration.toJavaInstant()
        val expirationMillis = expiration.toEpochMilli()
        val api = connectedTo(redisConnection).coroutines()
        val userSessions = buildUserSessionsKey(session.userId)
        // Set session with the expiration aligning with token expiration
        api.set(buildSessionKey(id), value, SetArgs.Builder.exAt(expiration))
        // Index the session ID against the user, dropping the sessions that have expired
        val now = System.currentTimeMillis().toDouble()
        api.zremrangebyscore(userSessions, Range.create(Double.NEGATIVE_INFINITY, now))
        api.zadd(userSessions, expirationMillis.toDouble(), id)
        // The index expires with the user's last session: NX sets an expiry on an index that has none, GT extends it
        // for a session that outlives the others, and nothing shortens it.
        api.pexpireat(userSessions, expiration, ExpireArgs.Builder.nx())
        api.pexpireat(userSessions, expiration, ExpireArgs.Builder.gt())
    }

    /**
     * Stores [value], a refresh of the session stored under [id], only if that session is still stored with
     * [previousRefreshToken], the refresh token the refresh used. A session deleted in the meantime (a logout) stays
     * deleted, and one another request refreshed first is kept. It indexes the session like [write].
     *
     * Returns true if it stored the session, false if it didn't.
     */
    suspend fun replaceRefreshed(id: String, previousRefreshToken: String, value: String): Boolean {
        val session = Json.decodeFromString<UserSession>(value)
        val api = connectedTo(redisConnection).coroutines()
        val replaced = api.eval<Long>(
            REPLACE_REFRESHED_SCRIPT,
            ScriptOutputType.INTEGER,
            arrayOf(buildSessionKey(id), buildUserSessionsKey(session.userId)),
            previousRefreshToken,
            value,
            session.expiration.toEpochMilliseconds().toString(),
            System.currentTimeMillis().toString(),
            id,
        )
        return replaced == 1L
    }

    override suspend fun invalidate(id: String) {
        val api = connectedTo(redisConnection).coroutines()
        // If the session exists, remove the user index value
        api.get(buildSessionKey(id))?.let {
            val session = Json.decodeFromString<UserSession>(it)
            api.zrem(buildUserSessionsKey(session.userId), id)
        }
        api.del(buildSessionKey(id))
    }

    override suspend fun read(id: String): String {
        val api = connectedTo(redisConnection).coroutines()
        return api.get(buildSessionKey(id))
            ?: throw NoSuchElementException("Session $id not found")
    }

    suspend fun listSessionsByUser(userId: String): List<UserSession> {
        val api = connectedTo(redisConnection).coroutines()
        val now = System.currentTimeMillis().toDouble()
        api.zremrangebyscore(buildUserSessionsKey(userId), Range.create(Double.NEGATIVE_INFINITY, now))
        val sessionKeys = api.zrange(buildUserSessionsKey(userId), 0, -1).map {
            buildSessionKey(it)
        }.toList()
        // MGET needs at least one key.
        if (sessionKeys.isEmpty()) return emptyList()
        @Suppress("SpreadOperator")
        return api.mget(*sessionKeys.toTypedArray()).mapNotNull {
            it.getValueOrElse(null)?.let { session ->
                Json.decodeFromString<UserSession>(session)
            }
        }.toList()
    }

    companion object {
        const val SESSION_KEY = "session"
        const val SESSIONS_KEY = "sessions"
        const val USER_KEY = "user"

        /**
         * KEYS: the session, the user's index. ARGV: the refresh token the stored session must still have, the new
         * session, its expiry and the current time in epoch milliseconds, the session id. One script, so nothing
         * changes the session between the check and the write.
         */
        private val REPLACE_REFRESHED_SCRIPT = """
            local current = redis.call('GET', KEYS[1])
            if not current or cjson.decode(current).refreshToken ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'PXAT', ARGV[3])
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', ARGV[4])
            redis.call('ZADD', KEYS[2], ARGV[3], ARGV[5])
            redis.call('PEXPIREAT', KEYS[2], ARGV[3], 'NX')
            redis.call('PEXPIREAT', KEYS[2], ARGV[3], 'GT')
            return 1
        """.trimIndent()

        fun buildSessionKey(sessionId: String): String = "$SESSION_KEY:$sessionId"
        fun buildUserSessionsKey(userId: String): String = "$USER_KEY:$userId:$SESSIONS_KEY"
    }
}

/**
 * The connection, opened first if it isn't yet. Opening blocks until Redis answers or the connect timeout passes, so
 * it runs on the IO dispatcher. A [Lazy] whose initializer throws is retried by its next access.
 */
suspend fun <T> connectedTo(connection: Lazy<T>, dispatcher: CoroutineDispatcher = Dispatchers.IO): T =
    if (connection.isInitialized()) connection.value else withContext(dispatcher) { connection.value }
