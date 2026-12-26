# Observability

The service writes logs, produces traces and metrics, and serves health endpoints. None of them needs a backend to run; traces go nowhere until you turn export on.

## Logs

- **Format.** JSON on stdout, one object per line (logstash-logback-encoder, configured in `logback.xml`).
- **Levels.** `logback.xml` sets them at startup. `PUT /cohort/logging/{name}/{level}` changes a logger's level while the service runs, and `GET /cohort/logging` lists them. Both are on the management port ([Deployment](deployment.md#ports)).
- **Correlation.** Lines written during a request carry its `request_id` and the active `trace_id` and `span_id`, so a trace leads straight to its logs and back. The request id is the client's `X-Request-Id` if it's well-formed, and a generated one otherwise ([API at a glance](../README.md#api-at-a-glance)).

## Tracing

Tracing uses OpenTelemetry, set up in `config/Tracing.kt`. A single `OpenTelemetry` instance is built by the SDK's autoconfigure module, so the exporter, endpoint, sampler and service name all come from the standard `OTEL_*` environment variables. Koin injects it into the instrumentation.

- **Inbound HTTP.** `KtorServerTelemetry` creates the root span of each request, and continues the caller's trace if the request carries one (`traceparent`).
- **Outbound HTTP.** `KtorClientTelemetry` on the shared client creates client spans for the Discord sign-in.
- **Database.** R2DBC queries, through `R2dbcTelemetry` wrapping the connection factory.
- **Redis.** Lettuce commands, through `LettuceTelemetry` on `ClientResources`.
- **OpenFGA.** Hand-written spans in `OpenFgaAuthorizationService`, because the SDK uses its own HTTP client, which isn't instrumented.
- **Trace context.** Requests to OpenFGA carry the trace context (`traceparent`), so OpenFGA's own spans can join the trace when it exports them. Requests to Discord don't: Discord is a third party, with no use for the service's trace ids or baggage.

**Export is off by default.** The template ships no tracing backend; choosing one (a Collector, Jaeger, Tempo, a vendor) belongs to whoever deploys the service. Spans are created but dropped until you opt in with the standard variables:

```bash
OTEL_TRACES_EXPORTER=otlp \
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317 \
OTEL_EXPORTER_OTLP_PROTOCOL=grpc \
./gradlew run
```

Point `OTEL_EXPORTER_OTLP_ENDPOINT` at any OTLP receiver. For a quick local view, run an all-in-one backend such as `docker run --rm -p 16686:16686 -p 4317:4317 jaegertracing/all-in-one` (Jaeger's UI is on `:16686`). The other `OTEL_*` settings (sampler, resource attributes, headers) are the SDK's standard ones.

**Sampling.** By default every request is traced (`parentbased_always_on`): its spans are recorded and, with export on, sent. Under heavy traffic that costs CPU in the service and storage in the backend. The usual setting in production is to keep a share of traces, chosen by trace id:

```bash
OTEL_TRACES_SAMPLER=parentbased_traceidratio
OTEL_TRACES_SAMPLER_ARG=0.1   # keep 10% of new traces
```

A request that arrives with a `traceparent` follows the caller's choice, so each trace is kept or dropped whole. A request that isn't sampled still has a trace id in its logs and passes it on to OpenFGA; only its spans aren't recorded.

The OpenTelemetry instrumentation libraries used here (`opentelemetry-ktor-3.0`, `-r2dbc-1.0`, `-lettuce-5.1`, `-logback-mdc-1.0`) are published only as `-alpha`. That's OpenTelemetry's naming for library instrumentation not yet declared stable, not a warning in itself. The core SDK and exporter are stable releases.

### Netty workaround (`disable.sfg`)

The app runs with `-Dio.ktor.internal.disable.sfg=true`, set in `build.gradle.kts`, the `Dockerfile` and the test tasks. It works around [KTOR-6802](https://youtrack.jetbrains.com/issue/KTOR-6802) (see also OpenTelemetry [#16430](https://github.com/open-telemetry/opentelemetry-java-instrumentation/issues/16430) and [#11101](https://github.com/open-telemetry/opentelemetry-java-instrumentation/issues/11101)).

On the Netty engine, a Ktor pipeline optimization (`SuspendFunctionGun`) leaks a coroutine `ThreadLocal`. A request handled by a pooled thread can then inherit the previous request's span, which drops `SERVER` spans and merges unrelated requests into one trace. Turning the optimization off fixes this with no measurable throughput cost (benchmarked on the plain pipeline path). The CIO and Jetty engines avoid the bug too, but would mean changing engines. `TracingLeakNettyTest` fails if the bug comes back. Remove the flag once KTOR-6802 is fixed upstream.

## Metrics

Metrics use Micrometer and are served in Prometheus format at `/metrics`, on the management port (`SERVER_MANAGEMENT_PORT`, 9090) and without authentication, never on the API's port ([Deployment](deployment.md#ports)). They include HTTP server metrics, JVM metrics (memory, garbage collection, threads), the R2DBC pool's gauges, the health check results, and the [job metrics](background-jobs.md#monitoring).

## Health

Both endpoints are on the management port, like `/metrics`. Probes and scrapes aren't traced or counted as HTTP requests.

- **`/health/live`** checks only the process: that no threads are deadlocked. It checks no dependency, so a dependency outage never gets the service restarted.
- **`/health/ready`** checks that Postgres answers a query, Redis answers a PING, and OpenFGA returns the store's model.
- **Answers.** Cohort runs each check in the background every 5 seconds, and both endpoints answer from the latest results: 200 when every check passes, 503 otherwise. The body is Cohort's JSON report of each check. The first results arrive about 5 seconds after startup; until then, both endpoints answer 503.
- **Starting without dependencies.** The service starts while Postgres, Redis or OpenFGA is down. The pool opens its connections in the background, the Redis connection opens on first use, and the OpenFGA store and model are looked up on first use. `/health/ready` reports unready until all three answer.

How to point Kubernetes probes at these is in [Deployment](deployment.md#health-probes).
