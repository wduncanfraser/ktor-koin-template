# Testing

**Unit tests** (`src/test/`) — Kotest FunSpec, no infrastructure needed:

```bash
./gradlew test
```

**Integration tests** (`src/integrationTest/`) — full-stack with real DB and Redis:

```bash
./gradlew integrationTest
```

- Testcontainers spins up PostgreSQL, Valkey and OpenFGA automatically
- dbmate migrations are applied inside the containers before tests run
- Each test truncates tables in `beforeEach` for isolation
- Tests exercise the full HTTP stack via Ktor's `testApplication`
- The shared `HttpClient` is replaced by a stand-in for Discord's token and identity endpoints (`DiscordStandIn.kt`), so sign-in and session refresh run without Discord
- Includes user-isolation tests verifying cross-user data access is denied, and viewer and editor sharing
- Every `/api/v1` response a test client receives is checked against the bundled spec (`ResponseContract.kt`): the status, the body, the content type and the declared headers such as `ETag`. A response that breaks the contract fails the test, so the contract is checked in both directions: requests at runtime, responses in the tests

Docker must be running for integration tests.

**Load test** (`e2e/`) — a k6 script that runs a fixed CRUD workload and cleans up after itself. It needs a session cookie; see [`e2e/README.md`](../e2e/README.md).
