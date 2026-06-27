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
Micrometer/Prometheus · springdoc-openapi · Testcontainers.

## Quick start

```bash
# Build
mvn -pl shortener-service compile

# Run the full stack (postgres + redis + service)
docker compose up --build

# Health (both deps wired)
curl localhost:8080/actuator/health
```

## API

| Method & path | Purpose |
| ------------- | ------- |
| `POST /api/v1/shorten` | Create (or idempotently return) a short URL. Body `{url, alias?, expiresAt?}`. |
| `GET /{code}` | Redirect (302) to the original URL. Unknown → 404, expired/inactive → 410. |
| `GET /api/v1/urls/{code}/stats` | `{clickCount, lastAccessedAt, createdAt, topReferrers[]}`. |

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

## Status

Active development. `shortener-service` implements shorten, redirect (with a
resilient Redis cache), and async click analytics. See the commit history and
[docs/architecture.md](docs/architecture.md) for delivery phases. The
`orchestrator-service` is not yet started.

## License

[MIT](LICENSE) © 2026 Mayank Sahu
