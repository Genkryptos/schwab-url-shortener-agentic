# schwab-url-shortener-agentic

A URL shortener (**the product**) plus a **governed agentic SDLC engine** that plans and drives its
delivery. Two parts: `shortener-service` is what ships; `orchestrator-service` is a typed-DAG
workflow engine that runs SDLC stages under explicit governance (gates, retries, rollback, policy,
human approval) with a reconstructable audit trail and reliability metrics.

## Modules

| Module | Purpose |
| ------ | ------- |
| `shortener-service` | The product: a Spring Boot 3 / Java 21 URL shortener (web · service · domain · repository · cache · analytics · ratelimit · config). |
| `orchestrator-service` | The governed agentic SDLC engine (CLI) that plans and drives delivery. See [its README](orchestrator-service/README.md). |
| `docs/` | [architecture.md](docs/architecture.md) (both parts + the requirement-4 mapping table) and [final-summary.md](docs/final-summary.md). |

## Prerequisites

- **JDK 21** (`export JAVA_HOME=$(/usr/libexec/java_home -v 21)` on macOS) — enforced by the build.
- **Docker** — for the local stack (`docker compose up`) and the Testcontainers integration tests.
- **An LLM provider key** — only for *live* orchestrator scenario runs: `ANTHROPIC_API_KEY`,
  `OPENAI_API_KEY`, or `OPENROUTER_API_KEY` to match `LLM_PROVIDER` (set via `orchestrator-service/.env`
  — copy `.env.example`). Automated tests use a fake LLM and need no key/network.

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
# (modules are independent — no root aggregator pom — so build each by its own pom)
mvn -f shortener-service/pom.xml verify

# Run the full stack (postgres + redis + service)
# If a local Postgres already owns :5432, set a different host port first:
#   cp -n .env.example .env   # then edit POSTGRES_HOST_PORT (Compose auto-reads root .env)
docker compose up --build

# Health, metrics, and API docs
curl localhost:8080/actuator/health
curl localhost:8080/actuator/prometheus | grep shortener_
open  localhost:8080/swagger-ui.html
```

## Running it with `make`

The repo root has a `Makefile` that is the simplest way to bring the product up: it starts Docker if
needed, builds the images, brings up Postgres + Redis + the shortener service, waits until healthy,
and prints the URLs. **Run every target from the repository root.** `make help` lists them all (it is
the source of truth); the full set:

| Target | What it does |
| ------ | ------------ |
| `make app-up` | Build the images and start the full stack (postgres + redis + shortener-service), then wait until the API reports healthy and print the URLs. Runs the helpers below as needed. |
| `make app-down` | Stop the stack. **Data volumes are preserved.** |
| `make app-restart` | `app-down` then `app-up`. |
| `make app-rebuild` | Rebuild images with `--no-cache`, then `app-up`. |
| `make app-logs` | Tail logs from all services (`Ctrl-C` to stop). |
| `make app-status` | Show container status (`docker compose ps`). |
| `make scenario NAME=greenfield` | Run one governed orchestrator scenario as a one-shot container (brings up Redis first). `NAME` ∈ `greenfield` \| `brownfield` \| `ambiguous` (default `greenfield`). |
| `make clean` | Stop the stack **and delete the data volumes** (destructive). |
| `make help` | List every target. |
| `make ensure-docker` | _(helper)_ Start the Docker daemon if it isn't running (Docker Desktop / Colima / `systemctl`) and wait for it. |
| `make ensure-env` | _(helper)_ Create the root `.env` from `.env.example` if it's missing. |
| `make wait-health` | _(helper)_ Poll `/actuator/health` until the service is healthy. |

**Host port.** The stack publishes the shortener on host port **`8080`** by default (the compose
default and `.env.example`). Override it without editing tracked files by setting `SHORTENER_HOST_PORT`
in the root `.env` (Compose reads it) or inline — e.g. `make app-up SHORTENER_HOST_PORT=8081`.
`make app-up` reads the same `.env` and prints the URL it actually mapped — **trust that output** over
the default here.

**Once up** (substitute your mapped port for `8080`):

- Health — <http://localhost:8080/actuator/health>
- Swagger UI — <http://localhost:8080/swagger-ui.html> (OpenAPI spec at `/v3/api-docs`)
- Metrics — <http://localhost:8080/actuator/prometheus>

**Prerequisites.** Docker (for the stack and the Testcontainers tests). For local Maven builds you
also need **JDK 21** — it is the enforced toolchain, and newer JDKs break the SpotBugs static-analysis
step (`export JAVA_HOME=$(/usr/libexec/java_home -v 21)` on macOS).

**Scenarios via `make`.** `make scenario NAME=<greenfield|brownfield|ambiguous>` runs a governed SDLC
scenario one-shot. Each run writes its artifact set, `audit-trace.txt`, and `metrics.txt` under
**`orchestrator-service/docs/scenarios/<name>/`** (bind-mounted back to the host). A live run needs an
LLM key in `orchestrator-service/.env` (copy its `.env.example`); release approval there defaults to
`APPROVAL_MODE=auto` (audited as a machine) — see the orchestrator README's
[Approval modes](orchestrator-service/README.md#approval-modes-interactive-vs-non-interactive).

## Orchestrator: governed SDLC scenarios

The `orchestrator-service` runs the SDLC as a governed DAG
(`requirements → design → implementation → (testing ∥ documentation) → release-readiness`, with
human approval at the release join). Three scenarios are wired:

```bash
cd orchestrator-service
cp -n .env.example .env   # set LLM_PROVIDER + the matching <PROVIDER>_API_KEY (./run loads .env)

./run greenfield     # build the create + redirect core
./run brownfield     # add the Redis cache (design must reason about the existing codebase)
./run ambiguous      # "add analytics" — requirements must surface ambiguities + assumptions
```

Keys live in env vars only (loaded from the gitignored `.env`, or exported in your shell) — never in
`application.yml`. `.env.example` lists what each provider needs.

Each run writes its deliverables to **`orchestrator-service/docs/scenarios/<name>/`**:

- `artifacts/<key>.md` — one file per produced artifact (requirements, design, implementation,
  test report, documentation, release decision).
- `audit-trace.txt` — the reconstructable, timestamped event log (every gate, retry, approval,
  rollback, policy result).
- `metrics.txt` — the reliability summary (success rate, retries, rollbacks, MTTR, latency).

### Run it via Docker (one-shot, alongside the stack)

The orchestrator is a CLI, so it runs as a **profiled one-shot** service — `docker compose up` does
**not** start it. Bring up the stack, then run a scenario in a container that shares the same Redis:

```bash
cp -n orchestrator-service/.env.example orchestrator-service/.env   # set LLM_PROVIDER + the key
docker compose up -d redis                                       # (or the full stack)
docker compose --profile orchestrator run --rm orchestrator greenfield
```

Keys come from `orchestrator-service/.env` (`env_file`); outputs are bind-mounted back to
`orchestrator-service/docs/scenarios/`. Release approval follows the provider selected at startup: the
shipped `.env.example` sets `APPROVAL_MODE=auto`, so a container run **auto-approves** (audited under a
non-human approver id); attach a TTY (drop `APPROVAL_MODE`, run in a terminal) for the interactive
`[y/N]` human gate, or run non-interactively without auto to have it **fail loudly with guidance**
rather than dead-end — see the orchestrator README's
[Approval modes](orchestrator-service/README.md#approval-modes-interactive-vs-non-interactive). Prefer
the host path? `cd orchestrator-service && ./run greenfield` does the same without Docker (needs JDK
21), or just `make scenario NAME=greenfield` from the repo root.

Build/test the engine with `mvn -f orchestrator-service/pom.xml verify` (JDK 21; Docker for the Redis IT).
Architecture and the **requirement-4 capability → code mapping table** are in
[docs/architecture.md](docs/architecture.md) Part 2; rationale and limitations in
[docs/final-summary.md](docs/final-summary.md).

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
- **Actuator exposure (accepted prototype limitation).** `/actuator/{health,info,prometheus}` are
  exposed **unauthenticated**, with `management.endpoint.health.show-details: always` — so component
  health (DB/Redis) and the full metric set are anonymously readable. Deliberate at this scope; the
  production fix is to restrict `/actuator/**` to an internal network/role and set `show-details:
  when-authorized`.

## API

| Method & path | Purpose |
| ------------- | ------- |
| `POST /api/v1/shorten` | Create (or idempotently return) a short URL. Body `{url, alias?, expiresAt?}`. Returns a one-time `managementToken` on 201 (save it). Rate-limited (see below). |
| `GET /{code}` | Redirect (302) to the original URL. Unknown → 404, expired/inactive → 410. |
| `GET /api/v1/urls/{code}/stats` | `{clickCount, lastAccessedAt, createdAt, topReferrers[]}`. Requires `X-Management-Token`. |
| `DELETE /api/v1/urls/{code}` | Soft-delete (`active=false`) + cache evict → 204. Requires `X-Management-Token` (missing → 401, wrong → 403). Unknown → 404. |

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

`shortener-service` implements shorten, redirect (with a resilient Redis cache), async click
analytics, rate limiting, and observability. `orchestrator-service` implements the governed engine
(typed DAG, gates, retries, fallback, rollback, safe-stop, policy, human approval), LLM-backed stages
behind a port, audit observability + reliability metrics, dynamic re-planning, and the three runnable
scenarios. See [docs/architecture.md](docs/architecture.md) and [docs/final-summary.md](docs/final-summary.md).

## License

[MIT](LICENSE) © 2026 Mayank Sahu
