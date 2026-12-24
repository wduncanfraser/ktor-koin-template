# Observability

Three signals: **metrics** on Micrometer → Prometheus (`/metrics`), **health** on Cohort (`/health/live`: no deadlocked threads; `/health/ready`: Postgres answers a query, Redis answers a PING, OpenFGA answers with the store's model), and **distributed tracing** on OpenTelemetry. The service starts while Postgres, Redis or OpenFGA is down: the pool opens its connections in the background, the Redis connection opens on first use, and the OpenFGA store and model are resolved on first use (and kept); `/health/ready` reports unready until all three answer. Logs are JSON on stdout, one object per line (logstash-logback-encoder, configured in `logback.xml`). Lines written during a request carry its `request_id` and the active `trace_id`/`span_id`, so a trace leads straight to its logs and back.

How to probe the service on Kubernetes is in [Deployment](deployment.md#health-probes).

## Tracing

Tracing is set up in `config/Tracing.kt`. A single `OpenTelemetry` instance is built by the SDK autoconfigure module — so exporter, endpoint, sampler, and service name all come from the standard `OTEL_*` environment variables — and injected via Koin into the instrumentation. Spans are produced for:

- **Inbound HTTP** — `KtorServerTelemetry`, the root span per request (extracts incoming trace context)
- **Outbound HTTP** — `KtorClientTelemetry` on the shared client (e.g. Discord OAuth), propagating context downstream
- **Database** — R2DBC queries, via `R2dbcTelemetry` wrapping the connection factory
- **Redis** — Lettuce commands, via `LettuceTelemetry` tracing on `ClientResources`
- **OpenFGA** — hand-rolled spans in `OpenFgaAuthorizationService` (the SDK uses its own HTTP client and isn't auto-instrumented)

**Span export is off by default.** This template deliberately ships no tracing backend — that choice (Collector, Jaeger, Tempo, a vendor, …) belongs to whatever deploys the app, not here. Spans are created but dropped until you opt in via the standard env vars:

```bash
OTEL_TRACES_EXPORTER=otlp \
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317 \
OTEL_EXPORTER_OTLP_PROTOCOL=grpc \
./gradlew run
```

Point `OTEL_EXPORTER_OTLP_ENDPOINT` at any OTLP receiver. For a quick local view, an all-in-one backend works, e.g. `docker run --rm -p 16686:16686 -p 4317:4317 jaegertracing/all-in-one` (Jaeger UI on `:16686`). Other `OTEL_*` knobs (sampler, resource attributes, headers) are standard SDK autoconfigure settings.

> The OTel library instrumentation artifacts (`opentelemetry-ktor-3.0`, `-r2dbc-1.0`, `-lettuce-5.1`, `-logback-mdc-1.0`) are published only as `-alpha` — that is OpenTelemetry's versioning convention for library instrumentation not yet declared GA, not a stability warning per se. The core SDK/exporter are stable releases.

## Netty engine workaround (`disable.sfg`)

The app runs with `-Dio.ktor.internal.disable.sfg=true` (set in `build.gradle.kts`, the `Dockerfile`, and test tasks). This works around [KTOR-6802](https://youtrack.jetbrains.com/issue/KTOR-6802) (see also OpenTelemetry [#16430](https://github.com/open-telemetry/opentelemetry-java-instrumentation/issues/16430) / [#11101](https://github.com/open-telemetry/opentelemetry-java-instrumentation/issues/11101)): on the **Netty** engine, Ktor's `SuspendFunctionGun` pipeline optimization leaks the coroutine `ThreadLocal`, so a request handled by a pooled worker thread inherits a previous request's OpenTelemetry span. The result is dropped `SERVER` spans and **independent requests merged into one trace**. Disabling SFG fixes it with no measurable throughput cost (benchmarked on the pure-pipeline path). Alternatives — the CIO/Jetty engines — avoid the bug but change the server engine. `TracingLeakNettyTest` fails if this regresses, and the flag should be removed once KTOR-6802 is fixed upstream.
