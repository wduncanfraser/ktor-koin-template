# ktor-koin-template

An opinionated Ktor template for async Kotlin web services. Encodes an API-first approach, domain-centric architecture inspired by practical elements of DDD and Onion Architecture, and typed error handling with `kotlin-result`. Intended as a starting point for new services rather than a tutorial project.

## Tech Stack

- **Framework:** Ktor 3 (Netty), Kotlin 2 on JDK 25, Koin 4 for dependency injection
- **API:** OpenAPI contract with Fabrikt-generated controllers and models, request validation against the spec, Kotlinx Serialization, Swagger UI at `/swagger`, RFC 9457 Problem Details
- **Database:** PostgreSQL through jOOQ on R2DBC, migrations with dbmate
- **Sessions:** Valkey through Lettuce; OAuth2 sign-in with Discord
- **Authorization:** OpenFGA (relationship-based access control)
- **Observability:** Cohort health checks, Micrometer + Prometheus metrics, OpenTelemetry tracing, JSON logs (Logback)
- **Testing and quality:** Kotest, Testcontainers, Detekt, Kover

## Layout

```text
src/main/kotlin/com/example/
  Application.kt         entrypoint
  config/                plugin and Koin wiring: database, Redis, OpenFGA, jobs, security, monitoring, tracing
  authn/                 sessions (Redis), signed cookies, Discord OAuth, /login /callback /sessions, POST /logout
  core/                  shared building blocks: API errors and paging, authorization, jobs, idempotency,
                         repository helpers, validation rules
  todolist/  todo/       feature modules: api (controller, mappers), services, domain, repository, validation
  user/                  the signed-in user's id
src/generated/           Fabrikt API code and jOOQ classes (generated; never edit)
src/integrationTest/     integration tests (Docker)
contracts/               OpenAPI source (multi-file), bundled into src/main/resources/openapi/todo.yaml
db/                      migrations, schema dump, migrations image
fga/                     OpenFGA authorization model and provisioner
e2e/                     k6 load test
docs/                    topic documentation (below)
```

## Running Locally

Signing in needs a Discord application (Discord Developer Portal → Applications) with
`http://localhost:8080/callback` as a redirect URL. Copy `.env.example` to `.env` (git-ignored), fill in the
credentials, and set `AUTHENTICATION_SESSIONSIGNINGKEY` to a new key from `openssl rand -hex 32`. Compose won't start the app without `.env`; `./gradlew run` doesn't read it, so export it first:
`set -a; . ./.env; set +a`.

```bash
# Start dependencies (DB, Redis, OpenFGA, run migrations)
docker compose up db valkey dbmate openfga-migrate openfga fga-provision

# Run the app
./gradlew run
```

Or run the full stack:

```bash
docker compose up
```

App starts on `http://localhost:8080`. Swagger UI at `http://localhost:8080/swagger`. Tracing is instrumented but exports nowhere by default — see [Observability](docs/observability.md) to send traces to an OTLP backend.

## Build & Test Commands

| Command | Description |
|---|---|
| `./gradlew build` | Compile, unit tests, integration tests, detekt |
| `./gradlew test` | Unit tests only |
| `./gradlew integrationTest` | Integration tests (requires Docker) |
| `./gradlew detektMain detektTest detektIntegrationTest` | Static analysis with type resolution (what CI runs) |
| `./gradlew detekt` | Quick static analysis without type resolution |
| `./gradlew detekt -PautoCorrect=true` | Static analysis with auto-fix |
| `./gradlew generateApi` | Regenerate Fabrikt API code from OpenAPI spec |
| `./gradlew jooqCodegen` | Regenerate jOOQ classes from live DB schema |
| `./contracts/lint.sh` | Lint OpenAPI contracts (requires Docker) |
| `./contracts/build.sh` | Bundle OpenAPI contracts → `src/main/resources/openapi/todo.yaml` (requires Docker) |

## Configuration

Settings come from environment variables (read by `src/main/resources/application.yaml`); unset ones take the defaults.

| Variable | Default | Meaning |
|---|---|---|
| `SERVER_PORT` | `8080` | Listen port |
| `SERVER_MAX_BODY_BYTES` | `1048576` (1 MiB) | Largest API request body; a larger one is a 413 |
| `LOG_LEVEL` | `INFO` | Minimum log level |
| `KTOR_SHUTDOWN_GRACE_PERIOD` / `KTOR_SHUTDOWN_TIMEOUT` | `5000` / `15000` | Shutdown grace period and hard timeout, in ms |
| `DATABASE_URL` | `r2dbc:postgresql://localhost:5432/todo` | R2DBC URL, without credentials |
| `DATABASE_USER` / `DATABASE_PASSWORD` | `todo` / `todo` | Database role and password |
| `DATABASE_POOLSIZE` | `10` | Pool connections (fixed size) |
| `DATABASE_ACQUIRETIMEOUT` | `5s` | The longest a request or job waits for a pool connection; past it the call fails (a request gets a 500, and the cause is logged) |
| `DATABASE_STATEMENTTIMEOUT` | `30s` | Postgres `statement_timeout` on every pooled connection: a statement that runs longer is cancelled, failing the call the same way |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | `localhost` / `6379` / `valkey` | Valkey, for sessions |
| `OPENFGA_APIURL` | `http://localhost:8081` | OpenFGA's API |
| `OPENFGA_STORENAME` / `OPENFGA_STOREID` | `todo` / unset | The store; set the id in any shared environment |
| `JOBS_WORKERS` | `2` | [Background jobs](docs/background-jobs.md) this replica runs at once; `0` runs none |
| `JOBS_RETENTION` | `336h` | How long a dead or orphaned job is kept before it's purged (14 days) |
| `JOBS_POLL_INTERVAL` | `1s` | How long an idle job worker waits before looking for due jobs again |
| `IDEMPOTENCY_TTL` | `24h` | How long an `Idempotency-Key` is remembered; a retry after this creates again |
| `CORS_ALLOWEDHOSTS` | unset | Comma-separated hosts whose `http` and `https` origins may call the API, with credentials (the session cookie). A wildcard is refused at startup. |
| `AUTHENTICATION_SESSIONCOOKIENAME` | `example-cookie-id` | The session cookie's name |
| `AUTHENTICATION_SESSIONSIGNINGKEY` | required | Hex key that signs session cookies, at least 32 bytes (generate one with `openssl rand -hex 32`); the service won't start without it |
| `AUTHENTICATION_OAUTH_CLIENTID` / `_CLIENTSECRET` | required | The Discord application's credentials; the service won't start without them |
| `AUTHENTICATION_OAUTH_CALLBACKURL` | `http://localhost:8080/callback` | Where Discord sends the browser back; `https` makes the session cookie `Secure` |
| `AUTHENTICATION_OAUTH_POSTLOGINREDIRECTURL` | `http://localhost:5173` | Where the browser goes after signing in |
| `OTEL_*` | export off | Standard OpenTelemetry SDK settings; see [Observability](docs/observability.md) |

**Browser and service callers.** `CORS_ALLOWEDHOSTS` only decides which browser origins may read the API's responses; it isn't access control, authentication is. Requests from other origins are still served, without CORS headers, and tools and other services don't send `Origin` at all. Leave it unset for a service no browser calls; `.env.example` and `compose.yaml` set the Vite dev server's origin. The session is a cookie from the Discord sign-in, which suits a web client: a service called by other services would authenticate them another way, such as bearer tokens or mTLS, which the template doesn't include.

## API at a glance

Every error is RFC 9457 Problem Details (`application/problem+json`): `type`, `title` (the status text), `status`, `detail`, `instance` (`urn:request:<request id>`) and, on a 400 or 422, `errors`. The error items, request validation and versioning rules are in [API](docs/api.md).

| Status | `type` (under `https://example.com/errors/`) | When |
|---|---|---|
| 400 | `bad-request` | The request doesn't match the contract: malformed JSON, a missing field, a wrong type, an unparsable parameter, a name that's empty or over 255 characters (code points, so an emoji counts once), an empty description, a `pageSize` outside 1–100, a `page` below 1, an `Idempotency-Key` that's empty or over 255 characters, or an `If-Match` that isn't `*` or a list of entity tags |
| 401 | `unauthorized` | No valid session (`Authentication required`), or sign-in failed (`/callback`: a mismatched `state`, denied consent, a code Discord rejects) |
| 403 | `forbidden` | The user can read the resource but lacks the permission |
| 404 | `not-found` | The resource doesn't exist, the user can't read it, or the id isn't a hyphenated UUID (any case) |
| 405 | `bad-request` | The path doesn't define the method; the `Allow` header lists the ones it does |
| 413 | `bad-request` | The body is over `SERVER_MAX_BODY_BYTES`, whether or not it declares its length |
| 412 | `precondition-failed` | The `If-Match` doesn't match the resource's current version (see [Concurrent updates](docs/concurrency.md)) |
| 415 | `bad-request` | The body isn't `application/json` |
| 422 | `idempotency-key-reused` | The `Idempotency-Key` was already used for a different request (see [Idempotency keys](docs/idempotency.md)) |
| 422 | `unprocessable-entity` | A rule the contract can't express, such as uniqueness or a date relative to now. The template has none yet: its field rules are in the contract, and the services check them again for callers that bypass HTTP |
| 500 | `server-error` | Anything unexpected. The cause is logged, never returned. |
| 502 | `bad-gateway` | Discord couldn't be reached or failed during sign-in (`/callback`) |

A request to `/api/v1` or `/sessions` without a valid session gets a 401, before routing; a frontend sends the user to `/login` itself ([Authentication](docs/authentication.md)). Every response carries `X-Request-Id`: the client's, if it sent a well-formed one (1–128 of `A-Z a-z 0-9 . _ + / = -`), otherwise a generated one. Log lines written during the request carry it.

## Documentation

| Doc | Covers |
|---|---|
| [Architecture](docs/architecture.md) | Layers, typed errors, transactions, where business rules live |
| [API](docs/api.md) | The contract workflow, request validation, error items, versioning |
| [Authentication](docs/authentication.md) | Discord sign-in, the session cookie, `/sessions`, logout |
| [Authorization](docs/authorization.md) | The OpenFGA model, checks, tuple cleanup, scaling the listings |
| [Background jobs](docs/background-jobs.md) | The Postgres job queue: semantics, operating it, its limits |
| [Idempotency keys](docs/idempotency.md) | Safe retries of the creates |
| [Concurrent updates](docs/concurrency.md) | Versions, `ETag` and `If-Match` |
| [Observability](docs/observability.md) | Metrics, health, logs and tracing |
| [Database](docs/database.md) | Migrations and jOOQ code generation |
| [Deployment](docs/deployment.md) | The service and migrations images, health probes |
| [Testing](docs/testing.md) | Unit, integration and load tests |
| [Continuous integration](docs/ci.md) | The CI jobs, the merge queue, Dependabot and image pins |
