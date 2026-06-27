# schwab-url-shortener-agentic

A URL shortener built under a governed, agentic SDLC.

## Modules

| Module | Purpose |
| ------ | ------- |
| `shortener-service` | The product: a Spring Boot 3 / Java 21 URL shortener (web · service · domain · repository · config). |
| `orchestrator-service` | The governed agentic SDLC engine (CLI) that plans and drives delivery. _(planned)_ |
| `docs/` | Design docs. Start with [docs/architecture.md](docs/architecture.md). Scenarios and summaries _(planned)_. |

## Tech stack (shortener-service)

Java 21 · Spring Boot 3 · Maven · PostgreSQL 16 · Redis 7 · Flyway · Bucket4j ·
Micrometer/Prometheus · springdoc-openapi · Testcontainers · Spotless · SpotBugs.

> **Build with JDK 21.** It is the project's target, and the static-analysis
> toolchain (SpotBugs/ASM) cannot yet read newer JDK runtime class files. The
> build enforces this and fails fast on the wrong JDK. Tests need Docker
> (Testcontainers).

## Quick start

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)   # macOS

# Full build: unit + integration tests + static analysis
mvn -pl shortener-service verify

# Run the full stack (postgres + redis + service)
docker compose up --build

# Health, metrics, and API docs
curl localhost:8080/actuator/health
curl localhost:8080/actuator/prometheus | grep shortener_
open  localhost:8080/swagger-ui.html
```

## Observability & quality

- **OpenAPI / Swagger UI** at `/swagger-ui.html` (spec at `/v3/api-docs`); every
  endpoint carries request/response examples and the shared error schema.
- **Metrics** at `/actuator/prometheus`: `shortener_shorten_requests_total`
  (create rate), `shortener_redirect_latency_seconds` (with percentiles),
  `shortener_cache_redirect_total` (hit/miss → ratio), and
  `shortener_ratelimit_rejected_total`.
- **Structured JSON logs** (logback + logstash encoder) with a correlation id on
  every request log line (MDC) and returned as the `X-Correlation-Id` header.
- **`mvn verify` gates the build**: Spotless (format/hygiene) and SpotBugs
  (static analysis) both fail the build on violation.

## API

| Method & path | Purpose |
| ------------- | ------- |
| `POST /api/v1/shorten` | Create (or idempotently return) a short URL. Body `{url, alias?, expiresAt?}`. Rate-limited (see below). |
| `GET /{code}` | Redirect (302) to the original URL. Unknown → 404, expired/inactive → 410. |
| `GET /api/v1/urls/{code}/stats` | `{clickCount, lastAccessedAt, createdAt, topReferrers[]}`. |
| `DELETE /api/v1/urls/{code}` | Soft-delete (`active=false`) + cache evict → 204. The code then resolves to 410. Unknown → 404. |

See [docs/architecture.md](docs/architecture.md) for the full design (idempotency,
SSRF validation, the redirect cache, and the error contract).

## Click analytics (async, bounded, best-effort)

Click recording is kept **off the redirect's critical path**. A redirect only
enqueues a click onto a bounded in-app queue and returns; a single background
worker drains the queue and writes to the database.

- **Capacity & overflow policy — reject (drop newest).** The queue has an explicit
  bounded capacity (`shortener.analytics.queue-capacity`, default 10000). When it
  is full, an incoming click is **dropped and counted** (metric
  `shortener.analytics.clicks.dropped`); the redirect is never blocked or failed.
  We drop the newest rather than evicting the oldest because rejection is a single
  atomic, non-blocking operation, it sheds load deterministically, and for click
  counts every event is equal so newest-vs-oldest is immaterial.
- **Loss semantics.** This is best-effort, in-memory buffering. On a hard crash
  (or shutdown beyond the drain window) queued-but-unwritten clicks are **lost** —
  acceptable for analytics.
- **When durability is needed (the Kafka point).** At multi-instance scale —
  where per-node in-app buffering loses events on crash and counters contend
  across instances — replace the in-app queue with a durable log: the
  `ClickEventSink` becomes a Kafka producer and a separate consumer owns
  aggregation. The producer (redirect path) is unchanged. We deliberately do
  **not** build Kafka at this scale.

## Rate limiting

`POST /api/v1/shorten` is rate-limited per client with Bucket4j (configurable;
default **20/min/IP**). Over the limit returns **429** with a `Retry-After`
header, using the standard error contract.

- **Key strategy.** The client key is the direct socket address
  (`getRemoteAddr()`). **Behind a proxy/load balancer** this is the proxy's
  address, so derive the key from a trusted `X-Forwarded-For`/`Forwarded` header
  (only as far back as your own proxies) or, better, the authenticated principal.
- **State scope.** Buckets are held in an in-memory map — **per instance**. A
  horizontally scaled fleet would let each node grant the full quota; for global
  enforcement back Bucket4j with a shared store (`bucket4j-redis`), which also
  bounds memory via key TTL (the in-memory map does not evict).

Config: `shortener.rate-limit.{enabled,capacity,period}`.

## Status

Active development. `shortener-service` implements shorten, redirect (with a
resilient Redis cache), and async click analytics. See the commit history and
[docs/architecture.md](docs/architecture.md) for delivery phases. The
`orchestrator-service` is not yet started.

## License

[MIT](LICENSE) © 2026 Mayank Sahu
