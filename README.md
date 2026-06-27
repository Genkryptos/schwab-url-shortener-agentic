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

## Status

Scaffold only — no business logic yet. See the commit history for delivery phases.

## License

[MIT](LICENSE) © 2026 Mayank Sahu
