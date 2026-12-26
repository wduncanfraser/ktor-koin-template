# Customizing

How to make the template your own service: renaming it, replacing the example todo API, and adding a feature module.

## Renaming

The template's names appear in a few groups. Change each group together.

- **The project name**, `ktor-koin-template`: `settings.gradle.kts`, the `Dockerfile` (the jar name), `config/Tracing.kt` (the default trace service name), the image tags in `delivery.yml`'s `docker-build` job and in `IntegrationTestBase`. `git grep -n ktor-koin-template` lists every place.
- **The root package**, `com.example`: set `basePackage` in `build.gradle.kts`. The build derives the rest from it: the group, the main class, the packages Fabrikt and jOOQ generate into, and the generated code that detekt and Kover leave out. Then move the source directories (`src/main/kotlin/com/example`, and the same under `src/test` and `src/integrationTest`), change the `package` and `import` lines, change `modules:` in `application.yaml`, and run `./gradlew generateApi jooqCodegen`. An IDE's package rename does most of this.
- **The Problem type URLs**, `https://example.com/errors/...`: `core/api/ProblemDetailsDefaults.kt`, `docs/api.md`, the README, and the tests that check them. Point them at a page you host.
- **The database**, `todo`: the database and the role the service connects as. They're set together in `db/dev/init-db.sh` (compose), the role migration `db/migrations/20250719163501_role_setup.sql`, compose's `DATABASE_URL`s, `application.yaml`'s defaults, the jOOQ codegen URL in `build.gradle.kts`, `delivery.yml`'s `db-codegen` job, and `IntegrationTestBase`. Rename the role in a new migration, not by editing the old one, if any database already has it.
- **The OpenFGA store**, `todo`: `OPENFGA_STORENAME`. The service looks the store up by this name, and compose's `fga-provision` creates it under the same variable, so setting it in `.env` is enough.
- **The contract**, `contracts/todo/` and its bundle `src/main/resources/openapi/todo.yaml`: renaming them means changing `contracts/build.sh`, `generateApi` in `build.gradle.kts`, `config/ContractValidation.kt`, and the `api-breaking-changes` job in `delivery.yml`. That job compares the bundle with `main`'s, so the PR that renames it fails the check once (see the next section).

## Replacing the example API

The todo lists and todos are an example. Replacing them removes their endpoints, which is a breaking change, so the PR that does it fails the `api-breaking-changes` check, and with it `required-pr-checks`. That's expected for this one PR: merge it with an administrator's override. From then on, the check compares changes with your own API.

Remove the example the same way you'd add a module (below), in reverse: its contract paths, its package, its Koin module, its routes, its OpenFGA types, and a migration that drops its tables.

## Adding a feature module

Follow `todolist/` as the example. A module that owns a resource needs:

1. **The contract.** Add its paths under `contracts/todo/paths/`, reference them from `contracts/todo/openapi.yaml`, then run `./contracts/build.sh` and `./gradlew generateApi`.
2. **The table.** Add a migration ([Database](database.md)), apply it, and run `./gradlew jooqCodegen`.
3. **Authorization.** Add the type to `fga/authorization-model.fga`, and a variant to `AuthorizationResource` and `AuthorizationResourceType` (`core/authorization/`). [Authorization](authorization.md) covers the model.
4. **The module.** A package with `api/` (the controller implementing the generated interface, and its contract mappers), `domain/`, `repository/` (and its record mappers), `services/` and `validation/`, and a Koin `module` that binds them, as in `todolist/TodoListModule.kt`.
5. **Wiring.** Add the Koin module to `config/Koin.kt`, and its routes to `config/Api.kt`. A job handler the module owns is bound as a `JobHandler` in its own Koin module ([Background jobs](background-jobs.md)).
6. **Tests.** Integration tests extend `IntegrationTestBase`; it empties every table before each test, so a new table needs nothing there.
