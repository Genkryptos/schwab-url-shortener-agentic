# Architecture — `schwab-url-shortener-agentic`

Two parts. **Part 1** is the product (`shortener-service`). **Part 2** is the governed
agentic SDLC engine (`orchestrator-service`) that plans and drives delivery of it, and
carries the requirement-4 capability → code mapping table. This document tracks the code as
it stands; sections marked _(pending)_ describe intended work that has not landed yet.

---

# Part 1 — Product: `shortener-service`

A study guide to how the URL shortener is built and, more importantly, **why**.

> TL;DR — A Spring Boot 3 / Java 21 service with a deliberately **pure domain**, a
> **database-owned schema** the app validates itself against at startup, and
> **collision-free short codes by construction**. Create is **idempotent** and
> **SSRF-aware**; redirects are **cache-aside** over Redis and degrade to the DB if
> Redis is down; clicks are recorded **off the hot path** via a bounded async
> queue; `POST /shorten` is **rate-limited**. Every failure returns **one stable
> error contract**, every request log line carries a **correlation id**, and
> `mvn verify` gates the build with **Spotless + SpotBugs**.

---

## 1. The big picture

```
                                HTTP clients
                                     │
                  ┌──────────────────▼───────────────────┐
   filters  ───▶  │ web  (controllers, DTOs, validation,  │  HTTP ⇄ use cases
   (correlation   │       global error handler)           │  no business rules
    id) +         └──────────────────┬───────────────────┘
   interceptor                       │
   (rate limit)      ┌───────────────▼───────────────┐
                     │ service (use cases, tx)        │  business logic
                     └───┬─────────┬─────────┬────────┘
                         │         │         │
            ┌────────────▼┐  ┌─────▼─────┐  ┌▼─────────────────────┐
            │ domain (pure)│  │ cache     │  │ repository (ports +  │
            │  Url, codegen│  │ RedirectC.│  │  JPA entities/writer)│
            │  validators  │  └─────┬─────┘  └──────────┬──────────┘
            │  exceptions  │        │                   │
            └──────────────┘   ┌────▼────┐     ┌────────▼────────┐
                               │  Redis  │     │   PostgreSQL    │
            analytics ─────────┘ (cache, │     │ (system of      │
            (async click queue → DB)      rate)│  record)        │
                                          └─────┘     └───────────┘

   config — beans: codegen, validators, clock, cache selection, OpenAPI, props
```

**Dependency rule:** arrows point inward. `web → service → domain`; `repository`,
`cache`, and `analytics` adapt the outside (JPA/Postgres, Redis, executors) onto
domain-shaped ports. The **domain depends on nothing** framework-related.

---

## 2. Modules

| Module | Status | Purpose |
| ------ | ------ | ------- |
| `shortener-service` | **active** | The product: Spring Boot 3 / Java 21 URL shortener. |
| `orchestrator-service` | **active** | The governed agentic SDLC engine (CLI) that plans and drives delivery — see Part 2. |
| `docs/` | active | This document, scenario outputs under `orchestrator-service/docs/scenarios/`, and `final-summary.md`. |

---

## 3. Package layout & the layering rule

Inside `com.mayank.shortener`:

| Package | Holds | Allowed to know about |
| ------- | ----- | --------------------- |
| `web` | Controllers, DTOs, validation, the global error handler, the correlation-id filter | `service`, `domain` |
| `service` | Use-case orchestration, transaction boundaries — **business logic** | `domain`, `repository`, `cache` |
| `domain` | Pure model: `Url`, `ShortCodeGenerator`, validators, exceptions | **nothing framework-related** |
| `repository` | Persistence ports + JPA entities + the `UrlWriter` adapter | `domain`, JPA/Spring Data |
| `cache` | `RedirectCache` port + Redis/no-op implementations | `domain` (values only) |
| `analytics` | Async click recorder + `ClickEventSink` (the Kafka seam) | `repository`, `domain` |
| `ratelimit` | Bucket4j limiter + interceptor | framework |
| `config` | Cross-cutting `@Configuration`, `@ConfigurationProperties` | framework |

Each package carries a `package-info.java` stating its responsibility.

### Why keep the domain pure?

The domain types have **no Spring and no JPA annotations**:

- **Testable in milliseconds** without a container or database (e.g. the pure
  tests for `Base62ShortCodeGenerator`, `SsrfGuard`, `UrlValidator`, `Aliases`).
- **Framework decisions stay reversible** — JPA mapping is an implementation
  detail of `repository`, not a property of the model.

The cost is a mapping seam (`UrlEntity ⇄ Url`); we accept it deliberately (§5).

---

## 4. The `Url` aggregate

`domain/Url.java` is an immutable aggregate:
`id, originalUrl, shortCode, createdAt, expiresAt (nullable), active, clickCount`.

- **Two factories, no setters.** `newUrl(...)` mints a fresh aggregate;
  `reconstitute(...)` rebuilds a loaded one. "New" vs "loaded" is explicit.
- **`Optional` for genuinely optional state** — `id()`, `expiresAt()`.
- **Time is always UTC** (`Instant`); see §6.

Persistence-only concerns (`urlHash`, `customAlias`) deliberately live on
`UrlEntity`, not the aggregate.

---

## 5. Persistence: schema is the source of truth

### Change-safety stance

Flyway owns the schema; migrations are the **single source of truth**. Hibernate
runs with `ddl-auto=validate` — at startup it compares the entities against the
live schema and **fails fast** on any drift. Hibernate never creates or alters
tables.

```
Flyway migrations ──▶ live schema ──▶ Hibernate `validate`
                                          match? ──▶ app starts
                                          drift? ──▶ app refuses to start ← intentional
```

`SchemaValidationMismatchTest` proves it: it boots `validate` against a `url`
table missing `click_count` and asserts startup is rejected.

### Migrations

- **`V1__init.sql`** — `url` table; `url_seq`; `ux_url_short_code` (unique index);
  `ix_url_short_code_active` (partial index for the active-lookup path).
- **`V2__add_idempotency_and_alias.sql`** — `custom_alias` (generated vs alias);
  `url_hash VARCHAR(64)` (SHA-256 of the normalized URL — a fixed-width digest is
  indexed instead of `original_url` to avoid btree row-size limits); the
  **partial unique index `ux_url_canonical`** on `url_hash`
  `WHERE NOT custom_alias AND expires_at IS NULL` (at most one canonical row per
  URL → idempotency, even under concurrency). Also steps `url_seq` to increment 1.
- **`V3__add_click_analytics.sql`** — append-only `click_event` log
  (`id, short_code, referrer, occurred_at`) + index on `short_code`. No FK to
  `url`: `short_code` is backed by a unique *index*, not a *constraint* (Postgres
  FKs need the latter), so the delete use case cleans up explicitly instead of
  relying on a redundant constraint.

### Application-owned id allocation

The short code is `Base62(id)`, so the id must be known **before** the INSERT.
Hibernate snapshots INSERT state at `persist()`, so a code set afterwards never
lands. `repository/UrlWriter` therefore pulls the id from `url_seq`
(`SELECT nextval`), sets id + code, then persists — one INSERT carrying both. It
is the single insertion point and holds only this persistence mechanic.

### The repository ports

`UrlRepository` (intent only): `findByShortCode`, `existsByShortCode`,
`findActiveByShortCode`, `findCanonicalByUrlHash`, `deactivateByShortCode`
(soft delete), `incrementClickCount` (async worker). `ClickEventRepository`:
append + aggregate reads (`findLastAccessedAt`, `findTopReferrers`). No business
logic in either.

---

## 6. Time is UTC, end to end

`Instant` everywhere, `TIMESTAMPTZ` columns, `hibernate.jdbc.time_zone=UTC`, and a
single injected `Clock` (system UTC) so time is testable and never depends on
server local time. Click `occurredAt` is captured at click time, not at async
processing time, so analytics stay accurate when writes lag.

---

## 7. Short-code generation

### The one justified abstraction

Most of this codebase avoids speculative interfaces. `ShortCodeGenerator` is the
deliberate exception: we **already know** the algorithm will change (the
enumeration trade-off), so the seam keeps that swap a one-line wiring change.

### Default: sequence → Base62, collision-free by construction

`Base62ShortCodeGenerator` encodes the sequence id to URL-safe Base62. Because the
sequence is unique and Base62 is a **bijection**, codes are unique with **no
random-and-check loop** — zero extra DB round-trips, no retry under contention.

**Trade-off:** sequential ids → enumerable codes. **Mitigation if it matters:**
encode a *permuted* id (keyed Feistel / HMAC salt) or a randomized step — still a
bijection, now unguessable — by swapping the implementation. That's why the
interface exists.

### Custom aliases

Aliases **bypass generation**; uniqueness falls to `ux_url_short_code`, and a
clash becomes a typed `AliasAlreadyExistsException` (409). Aliases and generated
codes share one namespace, so to keep them from ever colliding they are
**disjoint by length**: generated codes stay ≤ 7 chars (until id > `62^7`), and
aliases are required to be **≥ 8 chars** — no lookups or retries needed.

---

## 8. The HTTP API

| Method & path | Behaviour |
| ------------- | --------- |
| `POST /api/v1/shorten` | Create or idempotently return a short URL. **201** new / **200** existing. Rate-limited. |
| `GET /{code}` | **302** to the original URL (cache-aside). Unknown → **404**, expired/inactive → **410**. Records a click off-path. |
| `GET /api/v1/urls/{code}/stats` | `{clickCount, lastAccessedAt, createdAt, topReferrers[]}`. Requires `X-Management-Token`. Unknown → 404. |
| `DELETE /api/v1/urls/{code}` | **Soft delete** (`active=false`) + cache evict → **204**. Requires `X-Management-Token` (missing → 401, wrong → 403). Code then resolves to 410. Unknown → 404. |

**Idempotent create.** "Identical" = the normalized URL (lowercase scheme/host,
default port + fragment + userinfo dropped, empty path → `/`, query verbatim),
keyed by its SHA-256. On a plain create we look up the canonical row; on a miss we
insert. Concurrent identical creates race on `ux_url_canonical` — the loser
re-reads the winner's row. One row, same code to both, no retry storm.

**Validation & SSRF.** Only `http`/`https`; `SsrfGuard` rejects loopback,
link-local (incl. cloud metadata), RFC1918, IPv6 ULA, and `*.internal`/`*.local`
as `UnsafeUrlException` → 400. Pure and DNS-free (deterministic); the
resolve-and-re-check hardening for any future server-side fetch is documented as
deferred.

**One error contract.** A single `@RestControllerAdvice` maps every exception —
domain exceptions, bean validation, malformed JSON, rate-limit, and an `Exception`
fallback — to `{timestamp, status, errorCode, message, path}`. `errorCode` is a
stable token (`INVALID_URL`, `UNSAFE_URL`, `INVALID_ALIAS`, `ALIAS_ALREADY_EXISTS`,
`NOT_FOUND`, `GONE`, `UNAUTHORIZED`, `FORBIDDEN`, `RATE_LIMITED`, `VALIDATION_ERROR`,
`MALFORMED_REQUEST`, `INTERNAL_ERROR`). Stack traces and framework types never reach the client.

**Per-URL management token (delete & stats auth).** Delete and stats are **gated by a per-URL
capability token** — they are not anonymous. (Enumerable sequential codes mean that *without* this
gate an unauthenticated soft-delete would have been an anonymous, irreversible takedown and stats
would have leaked click data; the token closes exactly that.) Rather than add Spring Security to a
prototype, create mints a 256-bit capability token (`ManagementToken`), stores only its SHA-256 hash
(migration `V4`), and returns the plaintext **once** (`managementToken` on 201; omitted on the
idempotent 200). `DELETE` and `…/stats` require it in `X-Management-Token`, hashed and
**constant-time** compared to the stored hash: missing → **401 UNAUTHORIZED**, wrong → **403
FORBIDDEN**. Legacy rows (pre-`V4`, null hash) are not manageable. Token plaintext is never stored or
logged.

Every endpoint is documented in OpenAPI with request/response examples and the
error schema (§12).

---

## 9. Redirect cache (cache-aside + graceful degradation)

Only the **redirect lookup** is cached (`shortCode → originalUrl`); the create
path and stats are never cached.

```
lookup(code) ──hit──▶ return                     (RedirectCache)
      │
     miss ──▶ DB loadValid ──▶ store(code,url, ttl) ──▶ return
```

- **Correctness is invariant to cache state.** We populate only after the DB
  confirms the row is active and unexpired, and bound the TTL to
  `min(configured, time-to-expiry)` — so a hit can never serve an expired or
  unknown URL. Delete evicts.
- **Degrade, never fail.** `RedisRedirectCache` wraps every Redis call; a failure
  is treated as a miss → serve from the DB. The outage is logged **WARN once**
  (an `AtomicBoolean`, not per request) and recovery logged once. A redirect never
  5xx's on a cache outage. Proven by `RedisDownIT` (real Redis started then
  **stopped**).
- **Port + two impls.** `RedirectCache` → `RedisRedirectCache` /
  `NoOpRedirectCache`, selected at wiring time (Redis present + enabled, else
  no-op). The no-op is a real second implementation — this interface is justified.
- **Eviction on delete is best-effort:** if Redis is down during delete, the stale
  mapping lives at most until its (expiry-bounded) TTL — availability over
  immediate global eviction.

---

## 10. Click analytics (async, bounded, best-effort)

Click recording is kept **off the redirect's critical path**.

```
redirect ──record(code, referrer)──▶ [bounded queue] ──worker──▶ ClickEventSink ──▶ DB
              (O(1), non-blocking)        (reject when full)        (Kafka seam)
```

- **Mechanism.** A `ThreadPoolTaskExecutor` with a **single worker** and an
  **explicit bounded queue** (`shortener.analytics.queue-capacity`, default
  10000). The redirect thread only submits; the DB write happens on the worker. A
  single worker serializes the counter update, avoiding row-lock contention.
- **Overflow policy: reject (drop newest).** On a full queue the submission is
  rejected, counted, and metered — never blocking the redirect. Drop-newest is a
  single atomic op; for counts every event is equal so newest-vs-oldest is
  immaterial.
- **Loss semantics.** Best-effort in-memory buffering: queued events are lost on a
  hard crash (or shutdown past the drain window) — acceptable for analytics.
- **The Kafka point.** `ClickEventSink` is the seam: at multi-instance scale,
  replace the in-app queue + DB sink with a Kafka producer + a consumer that owns
  aggregation; the producer (redirect path) is unchanged. **Kafka is not built.**
- **Stats.** `clickCount` is the running counter on `url`; `lastAccessedAt` and
  `topReferrers` aggregate the `click_event` log — both written in the worker's
  transaction, so they stay consistent.

Proven by `StatsAnalyticsIT` (stats reflect clicks after the queue drains,
via Awaitility) and `RedirectAnalyticsDecouplingIT` (a blocking sink does not
delay the redirect; overflow drops while every redirect still 302s).

---

## 11. Rate limiting

`POST /api/v1/shorten` is rate-limited per client with Bucket4j (configurable;
default **20/min**). Over the limit → **429** with a `Retry-After` header, via the
standard error contract (`RATE_LIMITED`). A `RateLimitInterceptor` runs only on
that path and throws `RateLimitExceededException`, which the global handler renders.

- **Key strategy = client IP** (`getRemoteAddr()`). **Behind a proxy** that is the
  proxy's address, so derive the key from a trusted `X-Forwarded-For`/`Forwarded`
  header or the authenticated principal. Documented in the interceptor.
- **State is per-instance** (in-memory `ConcurrentHashMap<IP, Bucket>`). A scaled
  fleet would grant the full quota per node; for global enforcement back Bucket4j
  with a **shared store (`bucket4j-redis`)**, which also bounds memory via key TTL.

Proven by `RateLimitIT` (N+1 in-window → 429 + `Retry-After`).

---

## 12. Observability & operability

- **OpenAPI / Swagger.** `OpenApiConfig` + per-endpoint `@Operation`/`@ApiResponses`
  give request/response examples and the shared `ErrorResponse` schema. Spec at
  `/v3/api-docs`, UI at `/swagger-ui.html`.
- **Metrics** (Micrometer → `/actuator/prometheus`):
  `shortener_shorten_requests_total` (create rate, tagged `created`/`existing`),
  `shortener_redirect_latency_seconds` (Timer, 0.5/0.95/0.99 percentiles),
  `shortener_cache_redirect_total{result=hit|miss}` (→ hit ratio),
  `shortener_ratelimit_rejected_total`, and analytics gauges
  `shortener_analytics_clicks_{recorded,dropped}`.
  _(Naming note: avoid a `.created` suffix — Prometheus reserves `_created` and
  silently mangles the series.)_
- **Structured JSON logging.** `logback-spring.xml` uses the logstash encoder
  (JSON to console, includes MDC).
- **Correlation id.** `CorrelationIdFilter` (highest precedence) reuses a sanitized
  inbound `X-Correlation-Id` or generates one, puts it in the MDC (so every request
  log line carries it), echoes it as the `X-Correlation-Id` response header, and
  clears the MDC afterwards.
- **Health** reflects real dependency state (`db` + `redis` indicators); a Redis
  outage still serves redirects from the DB (§9).
- **Actuator exposure (accepted prototype limitation).** `/actuator/{health,info,prometheus}` are
  exposed **unauthenticated**, with `management.endpoint.health.show-details: always` — so component
  health (DB/Redis) and the full metric set are anonymously readable. Deliberate at this scope (like
  the per-instance rate-limit map, §11); the production fix is to restrict `/actuator/**` to an
  internal network/role and set `show-details: when-authorized`.

Config lives in `application.yml` under `shortener.{base-url,cache,analytics,
rate-limit}`, all env-overridable; `shortener.base-url` fails fast at startup if
blank. Verified by `ObservabilityIT`.

---

## 13. Build & quality gates

`mvn verify` runs unit + integration tests **and** static analysis; any violation
fails the build.

- **Spotless** (`check` @ `verify`) — format/hygiene: unused-import removal
  (cleanthat engine), import order, trailing-whitespace, end-with-newline. The
  steps are **engine-independent on purpose**: full formatters (google/palantir)
  reach into `javac` internals and break on newer JDKs.
- **SpotBugs** (`check` @ `verify`, effort Max) with an exclude filter for
  `EI_EXPOSE_REP(2)` (noise under Spring DI).
- **JDK 21 is enforced** (`maven-enforcer requireJavaVersion [21,22)`). It is the
  project's target, and SpotBugs/ASM cannot read newer JDK runtime class files —
  so the build fails fast with a clear message instead of a cryptic ASM crash.
  Build with `JAVA_HOME=$(/usr/libexec/java_home -v 21)`.

---

## 14. Running & testing

### Local stack

`docker-compose.yml` runs `postgres:16`, `redis:7`, and the service with
healthchecks; the service `depends_on` both `service_healthy`. Multi-stage
`Dockerfile`, non-root `temurin:21-jre`.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -f shortener-service/pom.xml verify   # tests + static analysis (needs Docker)
docker compose up --build
curl localhost:8080/actuator/health
```

### Test strategy (pyramid)

| Test | Kind | Proves |
| ---- | ---- | ------ |
| `Base62…`, `SsrfGuard`, `UrlValidator`, `Aliases`, `AliasAlreadyExists…` | pure unit | codegen, SSRF denylist, normalization, alias rules, typed exceptions |
| `UrlPersistenceTest`, `SchemaValidationMismatchTest` | Testcontainers PG | UTC round-trip, DB uniqueness, Flyway applies, `validate` rejects drift |
| `ShortenApiIT` | Testcontainers PG | create/idempotency, SSRF classes, 404/410, soft delete, error contract |
| `RedirectCacheIT`, `RedisDownIT`, `RedisDisabledIT` | Testcontainers PG (+Redis) | cache hit (no DB), evict-on-delete, **real Redis-down** degrade, no-op path |
| `StatsAnalyticsIT`, `RedirectAnalyticsDecouplingIT` | Testcontainers PG | stats after drain; slow sink doesn't delay redirect; overflow drops |
| `RateLimitIT` | Testcontainers PG | N+1 → 429 + Retry-After |
| `ObservabilityIT` | Testcontainers PG | OpenAPI examples + error schema, swagger-ui, custom metrics, correlation id |

Pure logic runs without infrastructure (fast, always); persistence and HTTP paths
run against a **real Postgres/Redis**, never in-memory substitutes. `*IT` run at
`verify` via failsafe; `*Test` run earlier under surefire.

> **Environment notes.** (1) Build with **JDK 21** (§13). (2) The local Docker
> daemon's min API version is above docker-java's default, so the build pins
> `docker.api.version` for the forked test JVM (override with
> `-Ddocker.api.version=...`).

---

## 15. Built vs. pending

**Built** — scaffold + compose; `Url` aggregate + `ddl-validate` change-safety;
collision-free Base62 codegen; create + redirect + stats + soft-delete endpoints
(idempotency, SSRF, one error contract); Redis cache-aside with graceful
degradation; async click analytics; per-IP rate limiting; OpenAPI, custom metrics,
JSON logging + correlation id; Spotless + SpotBugs gating `mvn verify`.

**Pending** — shared-store rate limiting + durable analytics log (Kafka) **at
multi-instance scale** (seams in place, deliberately not built now);
authentication/authorization (e.g. for delete). The `orchestrator-service` and
delivery scenarios are **built** — see Part 2.

> **No Kafka yet — the threshold.** Single Postgres + Redis + in-app async is
> right at current scale. Introduce a durable log (Kafka) when going
> multi-instance makes per-node click buffering lossy on crash and counter
> contention real, or when analytics throughput outgrows synchronous DB writes.
> That change is contained to `ClickEventSink` (§10) and the Bucket4j store (§11).

---

## 16. Decision index

| Decision | Rationale lives in |
| -------- | ------------------ |
| Domain stays framework-free | §3; `domain/package-info.java` |
| Schema owned by Flyway, app runs `validate` | §5; migration headers |
| Idempotency via `url_hash` + partial unique index | §5, §8; `V2` header |
| App-allocated ids (code = Base62(id) before insert) | §5; `UrlWriter` Javadoc |
| Sequence + Base62 over random + check | §7; `Base62ShortCodeGenerator` Javadoc |
| Exactly one strategy interface (codegen) | §7; `ShortCodeGenerator` Javadoc |
| Alias ≥ 8 chars → disjoint from generated codes | §7; `Aliases` Javadoc |
| SSRF denylist, DNS-free and pure | §8; `SsrfGuard` Javadoc |
| One error contract, no leaked traces | §8; `GlobalExceptionHandler` |
| Per-URL management token for delete/stats (no Spring Security) | §8; `ManagementToken`, `V4` migration |
| Cache-aside, correctness invariant to cache state | §9; `ShortenService` Javadoc |
| Degrade-not-fail on Redis outage (WARN once) | §9; `RedisRedirectCache` |
| Analytics off the hot path; reject overflow; Kafka seam | §10; `ClickAnalyticsRecorder`, `ClickEventSink` |
| Rate-limit key = IP now; Redis shared store later | §11; `RateLimitInterceptor`, `RateLimiter` |
| One error contract incl. 429 + Retry-After | §8, §11; `GlobalExceptionHandler` |
| Correlation id on every request log line | §12; `CorrelationIdFilter` |
| UTC everywhere | §6 |
| Build on JDK 21; Spotless + SpotBugs gate verify | §13; `pom.xml` |
| Pin Docker API version for tests | §14; `pom.xml` property comment |

---

# Part 2 — Orchestration: `orchestrator-service`

A generic, governed **workflow execution engine** that coordinates the SDLC over the
shortener. The design priority is **bounded autonomy**: stages execute automatically, but
governance (gates, retries, rollback, policy, human approval) is explicit, and every
transition is recorded in an append-only audit trail from which metrics are derived.

> All paths below are under `orchestrator-service/src/main/java/com/mayank/orchestrator/`.
> The module README ([orchestrator-service/README.md](../orchestrator-service/README.md))
> has the operational view; this section is the architecture + the req-4 mapping table.

## P2.1 Components & boundaries

Dependencies point inward; the **engine core has zero Spring imports** (verified by grep over
`engine/`). Spring lives only in `infrastructure/`, `config/`, `workflow/`, and the entrypoint.

```
infrastructure  (Spring · Redis · HTTP · stdin)   AnthropicLlmClient, RedisStateStore, ConsoleApprovalProvider
      │  depends on
workflow / stages / execution                     ScenarioCatalog, ScenarioRunner, LlmArtifactStage, WorkflowEngine
      │
governance / policy / graph / observability       gates, RetryPolicy, Fallback, PolicyEngine, DependencyGraph, WorkflowMetrics
      │
domain  (no framework)                            Stage, WorkflowContext, DecisionLog, StageResult
```

Ports keep infrastructure out of the core: `StateStore` (→ `InMemoryStateStore` /
`RedisStateStore`), `LlmClient` (→ `AnthropicLlmClient` / `OpenAiCompatibleLlmClient` / fakes,
selected by `LlmClientFactory`), `ApprovalProvider` (→ `ConsoleApprovalProvider` /
`AutoApprovalProvider` / `FailFastApprovalProvider`, selected at startup by `ApprovalConfig`;
injected lambdas in tests).

## P2.2 Orchestration model

A workflow is a `DependencyGraph` of `Stage`s. The graph validates acyclicity at construction
(Kahn's algorithm) and groups stages into **waves** — each wave is a set with no intra-wave
dependency, i.e. the parallelizable frontier. `WorkflowEngine` drives the graph wave by wave;
a single shared private `execute(active, …)` method backs both a full `run` and a
`replan` (which passes only the stale subset as `active`).

## P2.3 Control flow (per stage)

```
for each wave (filtered to the active set):
  safe-stop?  ─yes─▶ log SAFE_STOPPED, persist, return
  wave size 1 ──▶ entry gate ─blocked─▶ skip
                  policy (context-wide, pre-exec) ─violation─▶ rollback, fail
                  approval?   ─reject──▶ safe-stop
                  ENTERED ▶ execute (retry on RetryableException ▶ fallback)
                          ▶ Success ▶ artifact policy (post-exec, this stage's OWN
                                        namespaced artifact) ─violation─▶ compensate + rollback, fail
                                     ▶ exit gate ─reject─▶ compensate + rollback, fail
                                                  accept ▶ COMPLETED, persist
                          ▶ Failure ▶ compensate + rollback, fail
  wave size >1 ──▶ run branches on virtual threads; each branch lints its OWN artifact
                   post-execution (per-stage namespaced key) before the join; join, merge
                   deterministically; any branch failure ▶ rollback the wave + all prior completed
```

Policy runs in **two complementary phases**: the context-wide pre-execution check (secret scanning)
guards what a stage may *read*, while the artifact rules run **post-execution on each producing
stage's own namespaced artifact** — so every produced artifact is linted before it merges or
persists, including inside the parallel wave (see "Policy guardrails" in the req-4 table and the
orchestrator README).

State (`WorkflowContext` + `DecisionLog`) is persisted to the `StateStore` at every wave
boundary, so a run survives restart and is reconstructable.

## The SDLC DAG (text diagram)

```
requirements ─▶ design ─▶ implementation ─┬─▶ testing ───────┐
                                          └─▶ documentation ──┴─▶ release-readiness
                                              (run concurrently)     (JOIN; human approval)
```

`testing ∥ documentation` is the one parallel wave; `release-readiness` is the join and the
sole approval gate (satisfied by the human TTY console, an audited auto-approval for non-interactive
runs, or a fail-fast — see the approval rows below). Built by `workflow/SdlcWorkflow` (the `run-sdlc`
demo) and, with
scenario-specific validators, by `workflow/ScenarioCatalog` (greenfield/brownfield/ambiguous).

## Key decisions & rationale

- **Engine core is framework-free.** The orchestration logic is plain Java, unit-tested with
  fake stages in milliseconds; Spring is a wiring detail at the edges.
- **Metrics derive from the audit log, never parallel counters.** `WorkflowMetrics.from(log)`
  is a pure function — no engine-side bookkeeping that can drift from the trail.
- **Approval only on sequential waves.** Concurrent human approval over one channel is
  unsound, so an approval gate inside a parallel wave fails fast (misconfiguration).
- **Approval provider is selected at startup** (`ApprovalConfig`): human TTY console gate,
  audited auto-approval (`APPROVAL_MODE=auto`, recorded under a non-human approver id), or fail-fast
  with guidance when stdin is non-interactive and auto is unset — a machine approval is never logged
  as a human, and a non-interactive run never silently dead-ends.
- **Artifact policy is evaluated post-execution, per producing stage.** Each stage lints its OWN
  artifact (published under a per-stage namespaced key) before its output merges or persists — so the
  guardrails hold under the parallel `testing ∥ documentation` wave, where a single shared key would
  let one producer's clean artifact shadow another's dangerous one. Context-wide secret scanning still
  runs pre-execution.
- **Compensation failures are recorded, not swallowed** (`COMPENSATION_FAILED`); rollback is
  best-effort and continues past a throwing stage.
- **Re-plan reuses the run driver**, filtered to the stale set — no second execution path to
  keep in sync.
- **No Kafka / queue.** A CLI run drives one workflow; in-app async + per-wave persistence is
  right at this scale (see Part 1 §15 and `final-summary.md` for the threshold).

## Requirement-4 capability → code (the mapping table)

Every capability points at the concrete class/mechanism and the test that proves it.

| Capability | Implemented by | Proven by |
| ---------- | -------------- | --------- |
| **Dependency graph** (typed DAG, cycle rejection, deterministic order) | `engine/graph/DependencyGraph` (Kahn waves), `CyclicDependencyException`, `UnknownStageException` | `DependencyGraphTest` |
| **Entry / exit gates** | `engine/domain/EntryGate`, `engine/domain/ExitGate`; enforced in `WorkflowEngine.execute` | `WorkflowEngineTest` (entry skip, exit reject) |
| **Parallel + safe synchronization** | `WorkflowEngine.runParallelWave` (virtual threads, `CompletableFuture.allOf`, deterministic alphabetical context merge) over `DependencyGraph.waves()` | `SdlcWorkflowTest` (CyclicBarrier concurrency proof, join, no-deadlock) |
| **Context + decision lineage** | `engine/domain/WorkflowContext` (append-only `lineage`), `engine/domain/DecisionLog` + `DecisionEvent` | `WorkflowContextLineageTest`, `RedisStateStoreIT` (restart round-trip) |
| **Human approval (CLI)** | `engine/governance/ApprovalGate` · `ApprovalProvider` · `ApprovalDecision`; provider chosen at startup by `infrastructure/approval/ApprovalConfig` — `ConsoleApprovalProvider` (human TTY `[y/N]`), `AutoApprovalProvider` (`APPROVAL_MODE=auto`, audited as the non-human `non-interactive-auto-approver`), or `FailFastApprovalProvider` (non-interactive + no auto → fails loudly with guidance, never a silent reject) | `ApprovalGateTest` (approve/reject/audited), `ApprovalProviderSelectionTest` (three-way selection) |
| **Bounded retries (exp. backoff)** | `engine/governance/RetryPolicy` · `RetryableException` · `Sleeper`; `WorkflowEngine.executeWithRetry` | `RetryFallbackTest` |
| **Fallback** | `engine/governance/Fallback`; invoked on retry exhaustion in `executeWithRetry` | `RetryFallbackTest` |
| **Rollback (reverse, idempotent)** | `WorkflowEngine.rollback` / `triggerCompensation`; `Stage.compensate` | `RollbackTest` (reverse order, idempotent, compensate-throws audited) |
| **Safe-stop** | `engine/governance/StopSignal`; checked per wave in `WorkflowEngine.execute` | `SafeStopTest` (state preserved, distinct from failure) |
| **Policy guardrails** | `engine/policy/PolicyEngine` · `PolicyRule` · `PolicyVerdict`; `NoSecretInContextRule` (full-context, **pre-execution**) plus the `ArtifactScopedRule`s `ArtifactPathAllowlistRule` + `ArtifactContentLintRule` evaluated **post-execution per producing stage** on that stage's **per-stage namespaced** artifact key (so they hold under the `testing ∥ documentation` parallel wave, not only sequentially) | `PolicyEngineTest`, `ScenarioRunnerTest` (parallel-wave producer block) |
| **Audit observability** | `engine/domain/DecisionLog` (17 event types) + `engine/observability/AuditReport`; persisted via `StateStore` / `RedisStateStore` | `AuditReportTest`, `RedisStateStoreIT` |
| **Reliability metrics** | `engine/observability/WorkflowMetrics` (pure fn of the log); `WorkflowResult.metrics()` | `WorkflowMetricsTest` (counts reconcile, exact MTTR/latency) |
| **Dynamic re-planning** | `WorkflowEngine.replan`; `engine/execution/StalenessDetector`; `DependencyGraph.transitiveDependents` | `ReplanTest`, `StalenessDetectorTest` |

Supporting: LLM port `engine/llm/LlmClient` with **three config-selectable providers** behind two
adapters — `infrastructure/llm/LlmClientFactory` resolves `llm.provider` to `AnthropicLlmClient`
(anthropic) or `OpenAiCompatibleLlmClient` (openai + openrouter, shared OpenAI wire format), each
keyed from its own env var (fail-fast at startup), shared transport/security in `LlmHttp`, typed
`LlmException` (`AnthropicLlmClientTest`, `OpenAiCompatibleLlmClientTest`, `LlmClientFactoryTest`);
stages `LlmArtifactStage`, `LlmTestingStage`, `LlmDocumentationStage`; scenarios
`workflow/ScenarioCatalog` + `ScenarioRunner` (`ScenarioCatalogTest`, `ScenarioRunnerTest`).

## Build & test (Part 2)

`mvn verify` (JDK 21, Docker for the Redis IT) runs the pyramid: many fast core unit tests
(fake stages, no Spring), a `RedisStateStoreIT` (real Redis, Testcontainers), and an
in-process HTTP-mock test for the LLM transport. Spotless + SpotBugs gate the build. See the
module README for `./run <scenario>` and where artifacts/audit/metrics land.
