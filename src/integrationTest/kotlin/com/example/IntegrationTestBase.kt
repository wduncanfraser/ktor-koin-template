package com.example

import com.example.authn.RedisSessionStorage
import com.example.authn.UserSession
import com.example.config.AuthenticationConfig
import com.example.config.CorsConfig
import com.example.config.DatabaseConfig
import com.example.config.JobsConfig
import com.example.config.ManagementServerKey
import com.example.config.OAuthConfig
import com.example.config.OpenFgaConfig
import com.example.config.RedisConfig
import com.example.core.jobs.JobKind
import com.example.core.jobs.JobWorker
import com.example.generated.db.tables.references.JOB
import dev.openfga.sdk.api.client.OpenFgaClient
import dev.openfga.sdk.api.client.model.ClientReadRequest
import dev.openfga.sdk.api.configuration.ClientConfiguration
import dev.openfga.sdk.api.configuration.ClientReadOptions
import io.kotest.core.spec.Spec
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestCase
import io.ktor.client.*
import io.ktor.client.engine.apache5.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.sessions.*
import io.ktor.server.testing.*
import io.lettuce.core.api.StatefulRedisConnection
import io.opentelemetry.api.OpenTelemetry
import kotlinx.coroutines.future.await
import kotlinx.coroutines.reactive.awaitSingle
import kotlinx.serialization.json.Json
import org.jooq.DSLContext
import org.koin.ktor.ext.get
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer.POSTGRESQL_PORT
import org.testcontainers.utility.MountableFile
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

// Must stay abstract: Kotest discovers concrete Spec subclasses and would run the base class itself.
/**
 * A client for [application]'s management server. It listens on a real port, any free one in tests
 * (`configureMonitoring(managementPort = 0)`), so it isn't reachable through the test application's client.
 */
suspend fun managementClient(application: Application): HttpClient {
    val port = application.attributes[ManagementServerKey].engine.resolvedConnectors().single().port
    return HttpClient(Apache5) {
        defaultRequest { url("http://localhost:$port/") }
    }
}

@Suppress("AbstractClassCanBeConcreteClass")
abstract class IntegrationTestBase(body: IntegrationTestBase.() -> Unit = {}) : FunSpec() {
    private lateinit var testApp: TestApplication
    private val managementClients = mutableListOf<HttpClient>()

    val application: Application get() = testApp.application

    /**
     * Overridable so a test can inject an in-memory-exporter SDK to assert on spans.
     */
    protected open val openTelemetry: OpenTelemetry = OpenTelemetry.noop()

    init {
        body()
    }

    override suspend fun beforeSpec(spec: Spec) {
        super.beforeSpec(spec)
        testApp = TestApplication {
            application {
                integrationTestModule(
                    databaseConfig = databaseConfig(),
                    redisConfig = redisConfig(),
                    openFgaConfig = openFgaConfig(),
                    authConfig = testAuthConfig(),
                    corsConfig = CorsConfig(allowedOrigins = "http://localhost:5173"),
                    openTelemetry = openTelemetry,
                )
            }
        }
        testApp.start()
    }

    override suspend fun afterSpec(spec: Spec) {
        super.afterSpec(spec)
        managementClients.forEach { it.close() }
        if (::testApp.isInitialized) testApp.stop()
    }

    override suspend fun beforeEach(testCase: TestCase) {
        super.beforeEach(testCase)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().execute(TRUNCATE_ALL_TABLES)
        }
    }

    fun createTestClient(configure: HttpClientConfig<*>.() -> Unit = {}): HttpClient {
        return testApp.createClient {
            install(ContentNegotiation) { json() }
            install(ResponseContractValidation)
            install(Logging) {
                logger = Logger.DEFAULT
                level = LogLevel.INFO
            }
            configure()
        }
    }

    /** A client for the management server: health probes, metrics and log levels. Closed after the spec. */
    suspend fun createManagementClient(): HttpClient =
        managementClient(testApp.application).also { managementClients += it }

    suspend fun createAuthenticatedTestClient(
        session: UserSession = defaultTestSession(),
        configure: HttpClientConfig<*>.() -> Unit = {}
    ): HttpClient {
        val redisConnection = testApp.application.get<StatefulRedisConnection<String, String>>()
        val signedCookieValue = writeSignedSessionCookie(redisConnection, session)
        return testApp.createClient {
            install(ContentNegotiation) { json() }
            install(ResponseContractValidation)
            install(Logging) {
                logger = Logger.DEFAULT
                level = LogLevel.INFO
            }
            defaultRequest {
                header(HttpHeaders.Cookie, "$TEST_SESSION_COOKIE_NAME=$signedCookieValue")
            }
            configure()
        }
    }

    /**
     * Runs the jobs that are due, as a worker would (the test app runs none of its own); returns how many. These
     * include the recurring ones, which the first run registers.
     */
    suspend fun runDueJobs(): Int = testApp.application.get<JobWorker>().runDue(MAX_JOBS_PER_RUN)

    /** How many statements in the test database are waiting for a lock another transaction holds. */
    suspend fun lockWaits(): Int = testApp.application.get<DSLContext>()
        .resultQuery(
            "SELECT count(*)::int FROM pg_stat_activity " +
                "WHERE wait_event_type = 'Lock' AND datname = current_database()",
        )
        .awaitSingle()
        .get(0, Int::class.java)

    /** How many jobs of [kind] exist, due or not. */
    suspend fun jobCount(kind: JobKind): Int = testApp.application.get<DSLContext>()
        .selectCount().from(JOB).where(JOB.KIND.eq(kind.name)).awaitSingle().value1()

    /** Every stored tuple where [objectRef] (e.g. `"todo_list:<id>"`) is the object, as `"user|relation|object"`. */
    suspend fun fgaTuplesWithObject(objectRef: String): List<String> =
        readFga(ClientReadRequest()._object(objectRef))

    /** Every stored tuple linking a `[childType]:` object to [userRef] via [relation] (e.g. parent links). */
    suspend fun fgaTuplesWithUser(childType: String, userRef: String, relation: String): List<String> =
        readFga(ClientReadRequest()._object("$childType:").user(userRef).relation(relation))

    private suspend fun readFga(request: ClientReadRequest): List<String> {
        val client = openFgaClient()
        val results = mutableListOf<String>()
        var token: String? = null
        do {
            val options = ClientReadOptions().apply { token?.let { continuationToken(it) } }
            val response = client.read(request, options).await()
            response.tuples.forEach { results.add("${it.key.user}|${it.key.relation}|${it.key.getObject()}") }
            token = response.continuationToken.takeIf { it.isNotBlank() }
        } while (token != null)
        return results
    }

    private suspend fun openFgaClient(): OpenFgaClient {
        fgaClient?.let { return it }
        val config = ClientConfiguration().apiUrl("http://${openfga.host}:${openfga.getMappedPort(OPENFGA_PORT)}")
        val client = OpenFgaClient(config)
        val storeId = client.listStores().await().stores.firstOrNull { it.name == "todo" }?.id
            ?: error("OpenFGA store 'todo' not found")
        config.storeId(storeId)
        return client.also { fgaClient = it }
    }

    private var fgaClient: OpenFgaClient? = null

    companion object {
        // Every table but dbmate's, so a new table needs no change here.
        private const val TRUNCATE_ALL_TABLES = """
            DO $$ BEGIN EXECUTE (
                SELECT 'TRUNCATE TABLE ' || string_agg(format('%I', tablename), ', ')
                FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'schema_migrations'
            ); END $$
        """
        private const val REDIS_PORT = 6379
        private const val MAX_JOBS_PER_RUN = 100
        private const val OPENFGA_PORT = 8080

        // Same images as compose.yaml. Dependabot updates compose.yaml but can't see these strings;
        // scripts/check-image-pins.sh fails CI if they differ (and fixes them on Dependabot PRs).
        const val POSTGRES_IMAGE = "postgres:18-alpine"
        const val VALKEY_IMAGE = "valkey/valkey:9.2-alpine"
        const val OPENFGA_IMAGE = "openfga/openfga:v1.23.1"
        const val OPENFGA_CLI_IMAGE = "openfga/cli:v0.9.0"
        const val TEST_SESSION_SIGNING_KEY = "0101010101010101010101010101010101010101010101010101010101010101"
        const val TEST_SESSION_COOKIE_NAME = "test-session-cookie"

        val testNetwork: Network = Network.newNetwork()

        val postgres = PostgreSQLContainer(POSTGRES_IMAGE).apply {
            withNetwork(testNetwork)
            withNetworkAliases("db")
            withDatabaseName("todo")
            withUsername("todo")
            withPassword("todo")
        }

        val valkey = GenericContainer(VALKEY_IMAGE).apply {
            withExposedPorts(REDIS_PORT)
            waitingFor(Wait.forListeningPort())
        }

        val openfga = GenericContainer(OPENFGA_IMAGE).apply {
            withNetwork(testNetwork)
            withNetworkAliases("openfga")
            withCommand("run")
            withExposedPorts(OPENFGA_PORT)
            waitingFor(Wait.forHttp("/healthz").forPort(OPENFGA_PORT))
        }

        val fgaProvision = GenericContainer(OPENFGA_CLI_IMAGE).apply {
            withNetwork(testNetwork)
            withCopyToContainer(
                MountableFile.forHostPath("${System.getProperty("user.dir")}/fga"),
                "/model",
            )
            withCommand(
                "store", "create",
                "--api-url", "http://openfga:8080",
                "--name", "todo",
                "--model", "/model/authorization-model.fga",
            )
            withStartupCheckStrategy(OneShotStartupCheckStrategy().withTimeout(Duration.ofSeconds(30)))
        }

        // Run dbmate migrations using the internal docker network address
        // The migrations image built from db/Dockerfile: the same artifact a release ships.
        val dbmate = GenericContainer(
            ImageFromDockerfile("ktor-koin-template-migrations", false)
                .withFileFromPath(".", Path.of(System.getProperty("user.dir"), "db")),
        ).apply {
            withNetwork(testNetwork)
            withEnv("DATABASE_URL", "postgresql://db:5432/todo?sslmode=disable")
            withEnv("PGUSER", postgres.username)
            withEnv("PGPASSWORD", postgres.password)
            withCommand("--wait", "--wait-timeout", "10s", "migrate", "--strict")
            withStartupCheckStrategy(OneShotStartupCheckStrategy().withTimeout(Duration.ofSeconds(5)))
        }

        // Config factories mapping the shared containers to app config, reused by this base's
        // TestApplication and by real-engine tests (e.g. TracingLeakNettyTest) so they can't drift.
        fun databaseConfig(poolSize: Int = 5) = DatabaseConfig(
            url = "r2dbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRESQL_PORT)}" +
                "/${postgres.databaseName}",
            user = postgres.username,
            password = postgres.password,
            poolSize = poolSize,
            acquireTimeout = "5s",
            statementTimeout = "30s",
        )

        fun redisConfig() = RedisConfig(host = valkey.host, port = valkey.getMappedPort(REDIS_PORT), password = null)

        fun openFgaConfig() = OpenFgaConfig(
            apiUrl = "http://${openfga.host}:${openfga.getMappedPort(OPENFGA_PORT)}",
            storeName = "todo",
            storeId = null,
        )

        /** Jobs settings as `application.yaml` defaults them, with [workers] workers. */
        fun testJobsConfig(workers: Int) = JobsConfig(workers = workers, retention = "336h", pollInterval = "1s")

        fun testAuthConfig() = AuthenticationConfig(
            sessionCookieName = TEST_SESSION_COOKIE_NAME,
            sessionSigningKey = TEST_SESSION_SIGNING_KEY,
            oAuth = OAuthConfig(callbackUrl = "", clientId = "", clientSecret = "", postLoginRedirectUrl = ""),
        )

        /** Writes [session] to Redis via [connection] and returns the signed session-cookie value. */
        suspend fun writeSignedSessionCookie(
            connection: StatefulRedisConnection<String, String>,
            session: UserSession = defaultTestSession(),
        ): String {
            val sessionId = UUID.randomUUID().toString()
            RedisSessionStorage(lazyOf(connection)).write(sessionId, Json.encodeToString(session))
            return signedSessionCookie(sessionId)
        }

        /** The signed session-cookie value for [sessionId], without storing a session. */
        fun signedSessionCookie(sessionId: String = UUID.randomUUID().toString()): String =
            SessionTransportTransformerMessageAuthentication(TEST_SESSION_SIGNING_KEY.hexToByteArray())
                .transformWrite(sessionId)

        fun defaultTestSession() = UserSession(
            userId = "test-user-id",
            accessToken = "test-access-token",
            refreshToken = null,
            expiration = Clock.System.now() + 7.days,
        )

        fun secondTestSession() = UserSession(
            userId = "test-user-id-2",
            accessToken = "test-access-token-2",
            refreshToken = null,
            expiration = Clock.System.now() + 7.days,
        )
    }
}
