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

`e2e/` holds a k6 script that runs a fixed create, read, update and delete workload and cleans up after itself. It needs a session cookie; see [`e2e/README.md`](../e2e/README.md).

On a local `docker compose up`, OpenFGA, not the service, is the first bottleneck. Scale OpenFGA, or adopt the listing strategy in [Authorization](authorization.md#listing), before scaling the service.
