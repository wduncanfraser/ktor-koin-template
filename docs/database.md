# Database

The schema is managed with migrations, and jOOQ generates type-safe classes from it. This doc covers both, how to change the schema without downtime, and how to size the connection pool.

## Migrations

Migrations are SQL files in `db/migrations/`, with timestamped names, run by [dbmate](https://github.com/amacneil/dbmate). dbmate keeps a dump of the schema in `db/schema.sql`; commit it with the migration.

To change the schema:

1. Create a migration: a file `db/migrations/<YYYYMMDDHHMMSS>_<name>.sql` with a `-- migrate:up` section and a `-- migrate:down` section. `dbmate new <name>` writes one, if you have dbmate installed.
2. Write it, then apply it to the compose database: `docker compose up db dbmate`. This also rewrites `db/schema.sql`.
3. With the migrated database at `localhost:5432`, run `./gradlew jooqCodegen`. It regenerates jOOQ's table and record classes into `src/generated/` from the live schema; never edit them.

In an environment, migrations run from a versioned image before the new service version starts; see [Deployment](deployment.md#migrations-image).

## Changing the schema safely

During a deploy, the old and new versions of the service run at the same time. Migrations run first, while the old version is still serving, so each migration must work with both.

- **Add first, remove later.** Add a table, or a column that's nullable or has a default, in one release. Remove or rename a column only in a later release, once no running version uses it. A rename is an add, a copy and a later drop.
- **Fill large tables from a job.** Backfill a large table in batches from a background job, not in the migration. A single huge `UPDATE` holds its locks until it finishes.
- **Don't block queries.** Start a migration that alters a busy table with `SET lock_timeout = '5s';`. An `ALTER TABLE` waits for every open transaction on the table, and while it waits, every new query on that table waits behind it. With the limit, the migration fails instead, and you run it again later.
- **Build indexes without locking.** On a large table, use `CREATE INDEX CONCURRENTLY`, which doesn't block writes. It can't run inside a transaction, so start that migration with `-- migrate:up transaction:false`.

## Pool size

The service keeps a pool of database connections, and a request or job waits for a free one.

- **Per replica.** Each replica has its own pool of `DATABASE_POOLSIZE` connections (10 by default), shared by the API and the job workers. The pool keeps that many connections open.
- **The budget.** Every replica's pool, plus migrations, admin sessions and anything else on the server, must fit under Postgres's `max_connections` (100 by default). Leave a margin: with the default of 10, that's about 8 replicas. In compose, OpenFGA's own database is on the same server.
- **Bigger isn't automatically faster.** Postgres does the work on its CPU cores. Past a few connections per core, extra connections wait inside Postgres instead of in the pool. A common starting point is about twice the database's cores.
- **When to raise it.** When requests wait for a connection while the database still has CPU to spare. `r2dbc_pool_connections_pending` counts the requests waiting for one right now, and `r2dbc_pool_connections_acquired` reaching `r2dbc_pool_connections_max_allocated` means every connection is busy.
- **What it buys.** Once the service's own CPUs are the limit, a bigger pool mostly shortens the slowest responses (the ones that waited for a connection); it adds little throughput.
- **More replicas than the budget allows.** Put a connection pooler such as PgBouncer in front of Postgres. In its transaction mode, check the driver's prepared-statement settings first.
