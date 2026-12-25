# Database

The schema is managed with migrations, and jOOQ generates type-safe classes from it.

## Migrations

Migrations are SQL files in `db/migrations/`, with timestamped names, run by [dbmate](https://github.com/amacneil/dbmate). dbmate keeps a dump of the schema in `db/schema.sql`; commit it with the migration.

To change the schema:

1. Create a migration: `dbmate new <name>`.
2. Write it, then apply it: `dbmate up`. This also rewrites `db/schema.sql`.
3. With the migrated database at `localhost:5432`, run `./gradlew jooqCodegen`. It regenerates jOOQ's table and record classes into `src/generated/` from the live schema; never edit them.

In an environment, migrations run from a versioned image before the new service version starts; see [Deployment](deployment.md#migrations-image).
