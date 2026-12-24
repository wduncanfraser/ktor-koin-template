# Deployment

The two images a release ships, and how to probe the service.

## Service image

The `Dockerfile` builds the service image: a fat jar on a JRE, running as a non-root user. It sets
`JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"`. The heap is 75% of the container's memory
limit, not the JVM's default 25%; the rest is left for metaspace, thread stacks and Netty's direct buffers. Under
compose's `mem_limit: 512m` that's a 384 MB heap. On the first `OutOfMemoryError` the JVM exits, so the container is
restarted instead of running on broken (`/health/live` would still answer). Size the container's memory limit rather
than setting `-Xmx`. To change a flag, set `JAVA_TOOL_OPTIONS` in the deployment, keeping the other flag: the variable
replaces the image's value as a whole. Because the variable is set, the JVM prints one plain-text line at startup
(`Picked up JAVA_TOOL_OPTIONS: ...`) before the JSON logs begin.

## Migrations image

`db/Dockerfile` builds a **migrations image**: dbmate with `db/migrations/` baked in. Build and tag it alongside the service image so each release ships its schema changes as a versioned artifact, and run it before the new service version starts (a pre-deploy job, Helm hook or init container):

```bash
docker build -t todo-migrations db
docker run --rm -e DATABASE_URL="postgres://user:pass@host:5432/todo" todo-migrations
```

By default it waits for the database, runs `dbmate migrate --strict` (applies pending migrations in order, never creates the database), runs as a non-root user, and skips the schema dump. Compose, CI and the integration tests all use this image, so its `FROM` line is the only place the dbmate version is pinned. Compose overrides it for development: it mounts the working tree's `db/` and writes `db/schema.sql` back after migrating.

## Health probes

On Kubernetes, point the `livenessProbe` at `/health/live` and the `readinessProbe` (and a `startupProbe`, if you use one) at `/health/ready`. Liveness checks only the process, so a Postgres, Redis or OpenFGA outage takes replicas out of the load balancer instead of restarting them, which wouldn't bring the dependency back. Database waits are bounded too (`DATABASE_ACQUIRETIMEOUT`, `DATABASE_STATEMENTTIMEOUT` in [Configuration](../README.md#configuration)), so requests fail fast while Postgres is down rather than queueing. A statement that's long by design, such as a backfill run as a job, raises its own limit inside its transaction (`SET LOCAL statement_timeout = '10min'`) instead of loosening the default for every request.
