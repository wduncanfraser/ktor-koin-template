# Database

Migrations, the schema dump, and the jOOQ classes generated from the schema.

Managed by [dbmate](https://github.com/amacneil/dbmate). Migration files in `db/migrations/` using timestamped names. Schema dump at `db/schema.sql`, maintained automatically by dbmate.

```bash
dbmate up              # Apply pending migrations
dbmate new <name>      # Create a new migration file
./gradlew jooqCodegen  # Regenerate jOOQ classes from live DB schema (requires DB at localhost:5432)
```

`./gradlew jooqCodegen` generates jOOQ's table and record classes into `src/generated/` from the live schema, so run it after a migration (with the database migrated at `localhost:5432`); don't edit them.

Migrations ship to an environment as a versioned image, run before the new service version starts; see [Deployment](deployment.md#migrations-image).
