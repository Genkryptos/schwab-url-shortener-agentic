# Architecture — `shortener-service`

A study guide to how the URL shortener is built and, more importantly, **why**.
This document tracks the code as it stands; sections marked _(pending)_ describe
intended work that has not landed yet.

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
| `orchestrator-service` | _(pending)_ | The governed agentic SDLC engine (CLI) that plans and drives delivery. |
| `docs/` | active | This document and future ADRs/scenarios. |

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
| `GET /api/v1/urls/{code}/stats` | `{clickCount, lastAccessedAt, createdAt, topReferrers[]}`. Unknown → 404. |
| `DELETE /api/v1/urls/{code}` | **Soft delete** (`active=false`) + cache evict → **204**. Code then resolves to 410. Unknown → 404. |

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
`NOT_FOUND`, `GONE`, `RATE_LIMITED`, `VALIDATION_ERROR`, `MALFORMED_REQUEST`,
`INTERNAL_ERROR`). Stack traces and framework types never reach the client.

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
mvn -pl shortener-service verify      # tests + static analysis (needs Docker)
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
authentication/authorization (e.g. for delete); the `orchestrator-service` and
delivery scenarios.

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
| Cache-aside, correctness invariant to cache state | §9; `ShortenService` Javadoc |
| Degrade-not-fail on Redis outage (WARN once) | §9; `RedisRedirectCache` |
| Analytics off the hot path; reject overflow; Kafka seam | §10; `ClickAnalyticsRecorder`, `ClickEventSink` |
| Rate-limit key = IP now; Redis shared store later | §11; `RateLimitInterceptor`, `RateLimiter` |
| One error contract incl. 429 + Retry-After | §8, §11; `GlobalExceptionHandler` |
| Correlation id on every request log line | §12; `CorrelationIdFilter` |
| UTC everywhere | §6 |
| Build on JDK 21; Spotless + SpotBugs gate verify | §13; `pom.xml` |
| Pin Docker API version for tests | §14; `pom.xml` property comment |
