# Deployment

A release ships two images: the service, and the migrations that must run before it. This doc covers both, then shutdown, the ports, the Kubernetes probes, the service's limits and timeouts, and the metrics.

## Service image

The `Dockerfile` builds a fat jar on a JRE, run by a non-root user.

- **Heap.** The image sets `JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:+UseParallelGC"`. The heap is 75% of the container's memory limit, instead of the JVM's default 25%. The rest is left for metaspace, thread stacks and Netty's direct buffers. Under compose's `mem_limit: 512m`, that's a 384 MB heap.
- **Garbage collector.** Parallel. With less than 1792 MB of memory, or fewer than 2 CPUs, the JVM would choose the Serial collector, which collects on one thread. In the load test at compose's limits (2 CPUs, 512 MB), Parallel gave the most requests per second and spent about half as long paused as Serial. G1 avoided full collections, but served about 10% fewer requests per second. With much more memory or more CPUs, G1 may be the better choice.
- **Out of memory.** On the first `OutOfMemoryError` the JVM exits, so the container restarts instead of running in a broken state (`/health/live` would still answer).
- **Sizing.** Set the container's memory limit, not `-Xmx`.
- **Changing a flag.** Set `JAVA_TOOL_OPTIONS` in the deployment, and keep the other flags: the variable replaces the image's value as a whole.
- **Startup line.** Because the variable is set, the JVM prints one plain-text line at startup (`Picked up JAVA_TOOL_OPTIONS: ...`) before the JSON logs begin.

## Migrations image

`db/Dockerfile` builds the migrations image: dbmate with `db/migrations/` built in. Build and tag it with the service image, so each release's schema changes ship as a versioned artifact. To release:

1. Build the migrations image alongside the service image, with the same tag:
   ```bash
   docker build -t todo-migrations db
   ```
2. Run the migrations image against the database, before the new service version starts. Use a pre-deploy job, a Helm hook or an init container:
   ```bash
   docker run --rm -e DATABASE_URL="postgres://user:pass@host:5432/todo" todo-migrations
   ```
3. Start the new service version.

By default the image waits for the database, then runs `dbmate migrate --strict`: it applies pending migrations in order and never creates the database. It skips the schema dump. The image is dbmate's static binary on `distroless/static:nonroot`, so it runs as a non-root user and has no shell, package manager or database clients.

The image expects the database and the `todo` role the service connects as to exist already (`db/dev/init-db.sh` creates both for compose). The user in `DATABASE_URL` must be able to create the `uuid-ossp` extension and grant `pg_read_all_data` and `pg_write_all_data` to `todo`, as the first migrations do; on a managed Postgres, that's usually its admin user.

CI and the integration tests use this image. Compose and CI's schema check use the Dockerfile's `dev` target instead: the upstream dbmate image, whose `pg_dump` writes `db/schema.sql` back after migrating, with the working tree's `db/` mounted. The shipped image copies its dbmate from that stage, so the `dev` stage's `FROM` line is the only place the dbmate version is pinned.

## Shutdown

- **What happens.** On `SIGTERM` the service stops taking new requests. In-flight requests get `KTOR_SHUTDOWN_GRACE_PERIOD` (5 seconds) to finish, and are stopped at `KTOR_SHUTDOWN_TIMEOUT` (15 seconds). Workers stop taking new jobs at once, and running jobs get the grace period, while requests drain; a job still running then is stopped, and another replica runs it again once its lease passes.
- **A delay before stopping.** On Kubernetes, a pod is removed from the load balancer at about the same time it gets `SIGTERM`, so a few requests can still arrive after shutdown starts. Add a short delay before the signal, with Kubernetes's built-in `sleep` action:
  ```yaml
  lifecycle:
    preStop:
      sleep:
        seconds: 5
  ```
- **Grace period.** Kubernetes kills the pod after `terminationGracePeriodSeconds` (default 30). Keep it longer than the `preStop` delay plus the shutdown timeout. The defaults fit: 5 + 15 seconds.

## Ports

The service listens on two ports:

- **`SERVER_PORT` (8080)** serves the API, sign-in and logout. Route this one through the ingress.
- **`SERVER_MANAGEMENT_PORT` (9090)** serves `/health/live`, `/health/ready`, `/metrics` and `/cohort/logging`, without authentication. Never route it through an ingress: kubelet probes and Prometheus reach the pod's ports directly. A NetworkPolicy can limit it further, for example to the monitoring namespace.

The API port answers 404 on the management paths, so exposing it never exposes them. On shutdown, both ports stop together.

## Health probes

- **Which endpoint.** On Kubernetes, point the `livenessProbe` at `/health/live`, and the `readinessProbe` (and a `startupProbe`, if you use one) at `/health/ready`, both on the management port.
- **Why.** Liveness checks only the process. A Postgres, Redis or OpenFGA outage then takes replicas out of the load balancer instead of restarting them, which wouldn't bring the dependency back.
- **Under load.** `/health/ready` checks Postgres through the service's own pool, and each check has 2 seconds. If every connection stays busy for longer than that, the check fails and the replica leaves the load balancer until a connection frees up. Size the pool so that normal peaks don't do this ([Pool size](database.md#pool-size)).
- **Not public.** A failing check's entry in `/health/ready`'s body includes its error with a stack trace, which names hosts and the database. That's one reason the management port stays inside the cluster.

What the endpoints check is in [Observability](observability.md#health).

## Limits and timeouts

- **Bounded waits.** Requests fail fast while Postgres is down, instead of queueing: a wait for a pool connection is bounded by `DATABASE_ACQUIRETIMEOUT`, and each statement by `DATABASE_STATEMENTTIMEOUT` ([Configuration](../README.md#configuration)).
- **Other dependencies.** A Valkey command waits at most 2 seconds, and fails at once while the connection is down. A call to OpenFGA or Discord waits at most 10 seconds. OpenFGA calls aren't retried: a failed call fails the request, and a job retries through the queue. Connecting to any of them waits at most 5 seconds.
- **Long statements.** A statement that's long by design, such as a backfill run as a job, raises its own limit inside its transaction (`SET LOCAL statement_timeout = '10min'`) instead of loosening the default for every request.

## Metrics

`/metrics` is served on the management port, without authentication. Point Prometheus at that port on the pod. Then only what runs inside the cluster can read the service's metrics.

`/cohort/logging` is on the management port too. `GET` lists the loggers and their levels, and `PUT /cohort/logging/{name}/{level}` changes one while the service runs. Anyone who can reach it can turn logging off, or turn on logging verbose enough to record tokens: another reason the management port stays inside the cluster.
