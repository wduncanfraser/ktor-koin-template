# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```bash
./gradlew build                  # Build + run all checks (unit tests, integration tests, detekt)
./gradlew test                   # Unit tests only
./gradlew integrationTest        # Integration tests only (requires Docker for Testcontainers)
./gradlew detektMain detektTest detektIntegrationTest  # Static analysis with type resolution (what CI and `check` run)
./gradlew detekt                 # Quick static analysis without type resolution (skips type-aware rules)
./gradlew detekt -PautoCorrect=true  # Static analysis with auto-fix
./gradlew generateApi            # Regenerate Fabrikt API code from bundled OpenAPI spec
./gradlew jooqCodegen            # Regenerate jOOQ classes from live DB schema (requires DB at localhost:5432)
./gradlew run                    # Run the application locally
./contracts/lint.sh              # Lint OpenAPI contracts (requires Docker)
./contracts/build.sh             # Bundle contracts/ → src/main/resources/openapi/todo.yaml (requires Docker)
scripts/check-image-pins.sh      # Check image tags in tests/workflows match compose.yaml and Dockerfiles (--fix to sync)
./gradlew test --tests "com.example.todo.repository.mappers.TodoMapperTest"  # Single test class
./gradlew dependencies --write-locks  # Regenerate gradle.lockfile after dependency changes
```

Integration tests use Testcontainers (PostgreSQL + Valkey + OpenFGA + dbmate for migrations), so Docker must be running.

## Running Locally

```bash
# Start dependencies (DB, Valkey, OpenFGA, run migrations)
docker compose up db valkey dbmate openfga-migrate openfga fga-provision

# Run the app
./gradlew run
```

Or run the full stack with `docker compose up`. App starts on `http://localhost:8080`.

## Architecture

**Ktor + Koin + jOOQ** web service with an API-first (OpenAPI) approach.

### Code Generation (do not edit `src/generated/`)

- **API layer**: The OpenAPI source lives in `contracts/todo/` as a multi-file spec. `src/main/resources/openapi/todo.yaml` is the committed bundle — do not edit it directly. After changing contract source files, run `./contracts/build.sh` to rebundle, then `./gradlew generateApi` to regenerate Kotlin code. Generated models use `Contract` suffix. Contract changes within `/api/v1` must be backward compatible: CI's `api-breaking-changes` job (oasdiff against `main`) fails on a break, and a breaking change means a new path version (`docs/api.md`'s Versioning section).
- **Database layer**: jOOQ generates table/record classes from a live PostgreSQL schema. Run `./gradlew jooqCodegen` (requires running DB at localhost:5432).

### Layered Architecture (per feature module, e.g. `todo/`, `todolist/`)

1. **Controller** (`api/TodoListController.kt`) — Implements generated Fabrikt controller interface. Maps between API contracts and domain types. Converts service errors to `ProblemDetailsException` (RFC 9457 Problem Details).
2. **Service** (`services/TodoListService.kt`) — Business logic. Uses `kotlin-result` (`Result<T, ServiceError>`) for typed error handling. Manages transactions via `resultTransactionCoroutine`.
3. **Repository** (`repository/TodoListRepository.kt`) — jOOQ queries returning `RepositoryResult<T>`. Uses coroutine-based async execution via R2DBC. Writes are explicit: `insert` for a create (an existing id is a constraint violation, never an overwrite) and `update` for an update; there's no upsert. Both persist the `...ForSave` model through the same mapper (`toRecord`): which fields may change is a domain rule, so `update` adds only the version increment and its guard.
4. **Mappers** — Separate mapper objects for contract↔domain (`api/mappers/`) and domain↔record (`repository/mappers/`).

### Key Patterns

- **Result types everywhere**: Repository returns `RepositoryResult<T>`, service returns a module-specific result type (e.g. `TodoListServiceResult<T>`). Errors are mapped between layers (repository errors → service errors → HTTP exceptions). Uses `kotlin-result` library, not stdlib.
- **`resultTransactionCoroutine`** (`TransactionExtensions.kt`): Custom extension that wraps jOOQ's `transactionCoroutine` to automatically rollback on `Result` failure.
- **`resultReadSnapshotCoroutine`** (`TransactionExtensions.kt`): The same, in a `REPEATABLE READ READ ONLY` transaction. Paged listings (count + page) use it: under READ COMMITTED each statement gets its own snapshot, so the total could disagree with the rows.
- **Time limits** (`config/Database.kt`): the pool's `maxAcquireTime` (`DATABASE_ACQUIRETIMEOUT`) and Postgres's `statement_timeout` on every connection (`DATABASE_STATEMENTTIMEOUT`). Hitting either is a `RepositoryError.UnhandledException`, so a 500, like a lock timeout. Redis commands time out after 2 s and are rejected while disconnected (`config/Redis.kt`); OpenFGA and Discord calls after 10 s (`OpenFgaAuthorizationService`, with the SDK's retries off; `HttpTimeout` in `config/HttpClient.kt`); connecting to any of them after 5 s. They're constants, not settings: they only stop a hung call.
- **Updates and optimistic concurrency**: `todo_list` and `todo` have a `version` column, exposed as `version` in the bodies and as a strong `ETag` (`"<version>"`, `core/api/EntityTags.kt`). An update reads the row `FOR NO KEY UPDATE` (so it doesn't wait on a todo insert's foreign key `KEY SHARE` lock), checks the request's `VersionPrecondition` (`core/domain/`, parsed from `If-Match` by `EntityTags.parseIfMatch`) against the version read, applies the change through the domain model (business rules stay in the domain, not in SQL), then writes with the repository's `update`, which persists the `...ForSave` model and sets `version = version + 1`, guarded by `WHERE version = <the version read>`. A precondition that isn't met is the service's `PreconditionFailed` → a 412 (`preconditionFailed()`); zero rows from the guarded write is unexpected (a 500). A delete with `If-Match` reads under lock and checks the same way. Controllers set the `ETag` with `call.setETag` (Fabrikt generates no response headers); `respondCreated` sets it on a 201 and on an idempotent replay (from the stored body's `version`).
- **Repository helpers** (`core/repository/RepositoryErrorHandling.kt`): `runWrappingError` wraps jOOQ exceptions into `RepositoryError`, `mapExpectingOne` validates row counts, `toUnit` discards them where any count is fine, `toNotFoundIfNull` converts nulls, `toNullIfNotFound` and `ignoreNotFound` suppress not-found errors.
- **Pagination** (`core/repository/PaginationUtil.kt`): Shared helpers `calculateTotalPages` and `calculateOffset` used by all paginated repository queries. Listings order by `created_at`, then `id` (rows created in one transaction share a `created_at`), and skip the data query for a page past the last, so a huge `page` can't overflow the offset. Controllers resolve the optional `pageSize`/`page` query params with `PageParameters.resolve` (`core/api/PageParameters.kt`), which applies defaults; out-of-range values have already been rejected by `ContractValidation`.
- **Validation** (`core/validation/CommonFieldRules.kt`): Shared konform field rules (e.g. `itemName()`) reused across feature modules. Module-specific rules live in `<module>/validation/`. Each rule sets its `ErrorCode` as the konform constraint's `userContext`; it becomes the error item's `code` in a 422. The contract states the same field rules, so over HTTP they're 400s from `ContractValidation`; the konform rules guard callers that bypass HTTP, and are where rules a schema can't express belong.
- **Contract validation** (`config/ContractValidation.kt`): a route-scoped plugin on `/api/v1` checks each request's query parameters, declared headers and JSON body against the bundled spec (Atlassian's `openapi-request-validator-core`) before the controller, so every schema constraint is a 400 — Fabrikt generates no validation. It leaves unknown paths and methods to routing, non-JSON and oversized bodies to the 415/413 handling, and missing body members to deserialization (which names them). `DoubleReceive` lets the controller read the body again.
- **Error items**: Problem `errors` are the contract's `ErrorItemContract`s. Requests that don't match the contract (`ContractValidation`, `BadRequestException` in StatusPages, `PageParameters`) become 400s via `core/api/ContractViolations.kt` and `ErrorItems.kt`, with a fixed `detail` per `ErrorCode`; the library's message is only logged.
- **Background jobs** (`core/jobs/`, wired in `config/Jobs.kt`): a hand-rolled Postgres queue (the `job` table). Services enqueue with `JobQueue.enqueue(c.dsl(), kind, payload)` inside their `resultTransactionCoroutine`, so the job commits with the change; it returns an opaque `EnqueueError`. `JobQueue` is the only part services use: `JobRepository` holds the queries and is used only by `core/jobs` (the worker and the purge). Keep the same boundary for any mechanism reused across features: expose what using it takes plus the transaction, and its own error type, never `RepositoryError`. A `JobHandler` runs a `JobKind`, which sets the kind's `maxAttempts` and `timeout` (per kind, in code; `JOBS_RETENTION`/`JOBS_POLL_INTERVAL` are the deployment settings). Bind it as a `JobHandler` in the Koin module of the feature that owns it (`DeleteTuplesJobHandler` in `openFgaModule`, the idempotency purge in `idempotencyModule`); `jobsModule` binds only the queue's own `PurgeJobHandler`. A handler must be idempotent (at-least-once: a lost lease reruns it). Give it an `interval` to make it recurring (one row per schedule, rescheduled after each run). `JobWorker` claims with `FOR UPDATE SKIP LOCKED` and a lease, retries with backoff, leaves a job dead after `max_attempts`, waits longer after each failed claim (doubling from the poll interval to 30 s, `nextClaimWait`), and samples the queue into the `jobs.due`/`jobs.dead`/`jobs.lag` gauges every 15 s. `JOBS_WORKERS=0` runs no workers (integration tests do this and call `runDueJobs()`). Semantics are in `docs/background-jobs.md`.
- **Idempotency keys** (`core/idempotency/`, wired in `config/Idempotency.kt`): the two creates take an optional `Idempotency-Key` header. When the header is present, the controller builds an `IdempotentRequest` (`idempotencyKey?.let { call.idempotentCreate(userId, it, toContract) }`: the key, the request's fingerprint, and how to encode the 201 body) and answers with `call.respondCreated(outcome, toContract)`. The service runs its create through `idempotency.run(c.dsl(), request, mapError) { ... }` inside its `resultTransactionCoroutine`, so the key row (`idempotency_key`, queried by `IdempotencyRepository`) commits with the resource; it returns `Idempotent.Created` or `Idempotent.Replayed` (the stored status and body). `IdempotencyRepository` is used only by `Idempotency`, and `run`'s errors are `IdempotencyError` (`KeyReused`, or an opaque `Unexpected`), never `RepositoryError`. A key reused with a different fingerprint is `IdempotencyError.KeyReused` → the service's `IdempotencyKeyReused` → a 422 with a `header` error item. Expiry is `IDEMPOTENCY_TTL`; the `idempotency.purge_expired` job deletes expired rows. Semantics are in `docs/idempotency.md`.
- **Koin modules**: Each feature defines a Koin `module` (e.g. `todoModule`, `todoListModule`). All modules are assembled in `config/Koin.kt`. Infrastructure modules (database, redis, monitoring, tracing) are in `config/`.
- **Observability**: The management endpoints are on a second Netty server on `SERVER_MANAGEMENT_PORT` (9090), started by `configureMonitoring` (`ManagementServerKey`; any free port in integration tests, reached with `createManagementClient()`), with none of the API's plugins; the API port answers 404 on them. Metrics (Micrometer→Prometheus, `/metrics`) and health (Cohort: `/health/live` checks only the process, so Kubernetes liveness never restarts the service for a dependency outage; `/health/ready` checks the dependencies) are in `config/Monitoring.kt`. The service starts while Postgres, Redis or OpenFGA is down: the Redis connection is a `Lazy` opened on first use (`connectedTo`), and `OpenFgaAuthorizationService` resolves its store and model on first use; `/health/ready` reports unready until each answers (`PostgresHealthCheck`, `RedisHealthCheck`, `OpenFgaHealthCheck`). Distributed tracing is OpenTelemetry, in `config/Tracing.kt` — a single autoconfigured `OpenTelemetry` (driven by `OTEL_*` env vars) injected via Koin into Ktor server/client, R2DBC, and Lettuce instrumentation, plus hand-rolled spans in `OpenFgaAuthorizationService` (the OpenFGA SDK isn't auto-instrumented). Trace context goes to OpenFGA (the SDK's request interceptor, `traceContextInjector`) but not to Discord (the outbound client's telemetry has no propagators). `configureTracing()` must run before other logging/telemetry plugins. Logs are JSON (logstash-logback-encoder in `logback.xml`); MDC entries such as `request_id` and the active `trace_id` (via the logback OpenTelemetry MDC appender) become top-level fields. Span **export is off by default** (`otel.traces.exporter=none` in `config/Tracing.kt`) — no tracing backend is shipped; enable with `OTEL_TRACES_EXPORTER=otlp` + `OTEL_EXPORTER_OTLP_ENDPOINT`. The app runs with `-Dio.ktor.internal.disable.sfg=true` (build.gradle.kts, Dockerfile, test tasks) to work around KTOR-6802 — a Ktor SuspendFunctionGun ThreadLocal leak on Netty that otherwise merges independent requests into one trace; `TracingLeakNettyTest` guards it. See `docs/observability.md`.

### Authorization (OpenFGA / ReBAC)

Access control is relationship-based (ReBAC) via [OpenFGA](https://openfga.dev/), not ownership columns in the database. `fga/authorization-model.fga` is the source of truth for the model — read it directly. `docs/authorization.md` covers the conceptual model and the production-scaling caveats; this section is the in-code reference. The store/model are provisioned by the `fga-provision` service in `docker compose up`, and by equivalent Testcontainers in integration tests (`IntegrationTestBase`). In compose, OpenFGA persists to Postgres (its own `openfga` database via `db/dev/init-db.sh`); `openfga-migrate` creates OpenFGA's schema and `fga-provision` (`fga/provision/`) is idempotent — it creates the `todo` store only if absent, so repeated `up` doesn't duplicate stores.

Relations (`owner`/`editor`/`viewer`) are assigned only at the `todo_list` level; a `todo` inherits `can_read`/`can_write`/`can_delete` from its parent list and can't be shared independently. Adding per-todo sharing is a model change (add relations to `type todo`, union with the inherited ones), since checks already scope to the specific `AuthorizationResource` and tuple writes are generic — except deletion: a list delete cascades its todos in the database but cleans up tuples for the list only, so the todos' own relations would be left behind.

Core types (`core/authorization/`):

- **`AuthorizationService`** — interface (`check`, `listResourceIds`, `writeTuples`, `deleteTuples`, `deleteAllTuplesFor`), backed by `OpenFgaAuthorizationService`. `listResourceIds` backs the list endpoints (`GET /todo-lists`, `GET /todos`) so they return everything the caller can read, not just what they created; its scaling limits and the production alternative are on the method KDoc and in `docs/authorization.md`.
- **`deleteAllTuplesFor(type, id)`** removes *every* tuple involving a resource when it's destroyed (OpenFGA has no cascade/pattern-delete). It takes the resource's `AuthorizationResourceType` and id, since that's all a deletion needs; the job payload is the same `{"type","id"}` for every resource type, with the type as named in the model (`AuthorizationResourceType.modelName`). `deleteTodoList` and `deleteTodo` don't call it in the request: they enqueue a `DeleteTuplesJobHandler` (`authorization.delete_tuples`) in the row-delete transaction, which calls it after commit with retries. The links pointing at a type (a todo's `parent_list` for a list) are derived from the pinned model by `childLinks` (`ChildLink.kt`), from each relation's directly related user types, so a new relation in the model needs no code change; it cleans one level only. Ordering and chunking are on the method KDoc.
- **`AuthorizationResource`** — sealed interface identifying what's being checked (`TodoList`, `Todo`). **`AuthorizationResourceType`** mirrors it without an id (`listResourceIds` needs a type to query, not an id it doesn't have yet).
- **`Permission`** — sealed interface; `Permission.Common` (`CAN_READ`/`CAN_WRITE`/`CAN_DELETE`) covers the relations every resource type defines. Feature-specific permissions (e.g. `can_share`) would implement `Permission` directly.
- **`AuthorizationTuple`** — `UserRelation` (user → resource, e.g. owner) or `ResourceRelation` (resource → resource, e.g. a todo's `parent_list` link).
- **`AuthorizationError`** — `NotFound` (404, no access at all) vs `Forbidden` (403, can view but lacks the specific permission); `check` distinguishes these by falling back to a `CAN_READ` check. `CheckFailed`/`WriteFailed` are infrastructure failures, not permission outcomes.

Service methods validate and `check` *before* opening the transaction (`coroutineBinding { validate; check; ctx.resultTransactionCoroutine { ... }.bind() }`), so a slow OpenFGA call never holds a pooled DB connection. `writeTuples` is bound *inside* the `resultTransactionCoroutine` so a failed tuple write rolls back the whole operation — a resource is never left committed without its ownership tuple. Deletes go the other way: the tuple cleanup is a job committed with the row delete.

### Testing

- **Unit tests** (`src/test/`): Kotest `FunSpec` style. No special setup needed. Detekt runs on test sources as well as main.
- **Integration tests** (`src/integrationTest/`): Use Ktor's `testApplication` with a custom `integrationTestModule` that wires up Testcontainers (PostgreSQL, Valkey, OpenFGA) and runs dbmate migrations. Its shared `HttpClient` is a Ktor `MockEngine` standing in for Discord's token and identity endpoints (`DiscordStandIn.kt`), so the OAuth callback and session refresh are tested without Discord. `IntegrationTestBase` provides helpers for creating authenticated test clients with injected sessions. Its clients check every `/api/v1` response against the bundled spec (`ResponseContractValidation`, in `ResponseContract.kt`) and fail the request with an `AssertionError` on a violation: the generated controllers type only the success body, so this is what checks statuses, headers (`ETag`) and Problems. A test that must receive an off-contract response needs its own client. Each test truncates tables in `beforeEach`.

### Database Migrations

Managed by [dbmate](https://github.com/amacneil/dbmate). Migration files in `db/migrations/`. Schema dump in `db/schema.sql`.

```bash
dbmate new <name>  # Create a new migration file
dbmate up          # Apply pending migrations
```

`db/Dockerfile` is the migrations image (dbmate's static binary + baked-in migrations on distroless nonroot, no schema dump), used by CI and the integration tests. Its `dev` target is the upstream dbmate image, which has `pg_dump`: compose and CI's schema check use it with `db/` mounted. The `dev` stage's `FROM` is the only dbmate pin.

### Container image

The service image (`Dockerfile`) sets `JAVA_TOOL_OPTIONS` (heap 75% of the container's memory limit, exit on the first `OutOfMemoryError`). Change JVM sizing there, not in `ENTRYPOINT`, so a deployment can override it with the variable.

### Image pins

Image tags live in `compose.yaml` and the Dockerfiles (Dependabot-tracked; `redocly/cli`, used by `contracts/*.sh`, is a `compose.yaml` service under the `tools` profile) and are copied into `IntegrationTestBase` and workflow `services:`. `scripts/check-image-pins.sh` fails CI if a copy differs; `--fix` rewrites the copies. Change an image tag in `compose.yaml`/the Dockerfile first, then run `scripts/check-image-pins.sh --fix`.

## The other templates

go-service-template and rust-service-template serve the same API on the same database schema, and svelte-template is a frontend for it. The [templates](https://github.com/wduncanfraser/templates) repository explains the foundations they share, and lists them. Its `docs/backends.md` lists the files kept identical across the backends (`contracts/`, `db/migrations/`, `db/Dockerfile`, `fga/`, `e2e/`, `.env.example`, ...) and the deliberate behavioral differences, and its drift check reports shared files that differ. A change to a shared file or to behavior listed there belongs in the other backends too, and a contract change also in svelte-template's copy of the spec. Comparisons with the other templates belong only in that doc: the README, `docs/` and the code comments describe this template on its own.

## Documentation

The README is the at-a-glance page: what the template is, its layout, running it, the commands, configuration and the API's statuses. Everything else is a topic doc under `docs/` (architecture, API, authentication, authorization, background jobs, idempotency, concurrency, observability, database, deployment, testing, CI, customizing), indexed at the end of the README. A new mechanism gets its own doc and an index row, not a README section; keep the file names the same as in the ported templates.

## Style

- Max line length: 120 characters
- Detekt config: `config/detekt.yml` (`buildUponDefaultConfig = false`: the file lists every rule, so a rule missing from it is off). Run the type-resolution tasks above to check it: plain `detekt` silently skips rules such as `UnsafeCallOnNullableType`, `IgnoredReturnValue` and `UseRequire`. Generated code is excluded.
- Max 2 return statements per function (excluding lambdas)
- Max 5 function parameters, 6 constructor parameters
- Wildcard imports banned except `io.ktor.*`
