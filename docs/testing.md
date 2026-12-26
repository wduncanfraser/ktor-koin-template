# Testing

The template has unit tests, integration tests against real dependencies, and a load test.

## Unit tests

Unit tests (`src/test/`) use Kotest's `FunSpec` style and need nothing external: `./gradlew test`.

## Integration tests

Integration tests (`src/integrationTest/`) run the whole service against real Postgres, Valkey and OpenFGA: `./gradlew integrationTest`. Docker must be running.

- **Containers.** Testcontainers starts PostgreSQL, Valkey and OpenFGA, and the migrations image applies the migrations before the tests run.
- **Isolation.** Each test truncates the tables in `beforeEach`.
- **Full stack.** Tests send requests through the whole HTTP stack with Ktor's `testApplication`.
- **No Discord.** The shared `HttpClient` is replaced by a stand-in for Discord's token and identity endpoints (`DiscordStandIn.kt`), so sign-in and session refresh run without Discord.
- **Coverage.** Among others, tests check that users can't reach each other's data, and that viewer and editor sharing work.
- **Responses checked against the contract.** Every `/api/v1` response a test client receives is checked against the bundled spec (`ResponseContract.kt`): the status, the body, the content type, and declared headers such as `ETag`. A response that breaks the contract fails the test. Requests are checked at runtime, so the contract is checked in both directions.

## Load testing

`e2e/` holds a k6 script that runs a fixed create, read, update and delete workload and cleans up after itself. It can run each virtual user as its own user, from sessions that `e2e/seed-sessions.sh` writes into Redis, or every virtual user as you, from your own session cookie. See [`e2e/README.md`](../e2e/README.md).

```bash
cd e2e
SESSION_SIGNING_KEY="<hex signing key>" ./seed-sessions.sh 500
k6 run -e SESSIONS_FILE=sessions.json load-test.ts
./seed-sessions.sh --clean
```

On a local `docker compose up`, the service's two CPUs are the first limit: they're fully used while OpenFGA and Postgres still have room. More replicas, or more CPUs for each, raise it. Of the dependencies, OpenFGA uses the most CPU; [Authorization](authorization.md#listing) describes a listing strategy that needs less of it.
