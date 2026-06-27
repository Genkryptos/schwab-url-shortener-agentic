# Architecture — `shortener-service`

A study guide to how the URL shortener is built and, more importantly, **why**.
This document tracks the code as it stands; sections marked _(pending)_ describe
intended work that has not landed yet.

> TL;DR — A Spring Boot 3 / Java 21 service with a deliberately **pure domain**,
> a **database-owned schema** that the app validates itself against at startup,
> and **collision-free short codes by construction**. Create is **idempotent** and
> **SSRF-aware**; every failure returns **one stable error contract**. Abstractions
> are kept to the single place we know one is justified.

---

## 1. The big picture

```
┌─────────────────────────────────────────────────────────────┐
│                         HTTP clients                          │
└───────────────────────────────┬───────────────────────────── ┘
                                 │
                    ┌────────────▼────────────┐
                    │   web   (controllers,    │   HTTP ⇄ use-case translation
                    │         DTOs, validation)│   no business rules
                    └────────────┬────────────┘
                                 │
                    ┌────────────▼────────────┐
                    │ service (use cases,      │   orchestration, transactions
                    │         transactions)    │   business logic lives here
                    └──────┬───────────┬───────┘
                           │           │
           ┌───────────────▼──┐    ┌───▼─────────────────────┐
           │ domain (pure)     │    │ repository (ports +     │
           │  Url aggregate     │    │   JPA adapters/entities)│
           │  ShortCodeGenerator│    │  UrlRepository,         │
           │  exceptions        │    │  UrlEntity              │
           └───────────────────┘    └───────────┬─────────────┘
                                                 │
                                     ┌───────────▼───────────┐
                                     │ PostgreSQL  +  Redis   │
                                     └───────────────────────┘

         config — cross-cutting beans (Redis, OpenAPI, rate-limit, metrics)
```

**Dependency rule:** arrows point inward. `web → service → domain`, and the
`repository` layer adapts the outside (JPA/Postgres) onto domain-shaped ports.
The **domain depends on nothing** framework-related.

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
| `web` | REST controllers, request/response DTOs, validation, exception handling | `service`, `domain` |
| `service` | Use-case orchestration, transaction boundaries — **business logic** | `domain`, `repository` |
| `domain` | Pure model: `Url` aggregate, `ShortCodeGenerator`, domain exceptions | **nothing framework-related** |
| `repository` | Persistence ports + JPA adapters and entities | `domain`, JPA/Spring Data |
| `config` | Cross-cutting `@Configuration` (Redis, OpenAPI, rate limiting, metrics) | framework |

Each package carries a `package-info.java` stating its responsibility, so the
intended boundary is documented at the boundary itself.

### Why keep the domain pure?

The domain types (`Url`, `ShortCodeGenerator`, `AliasAlreadyExistsException`)
have **no Spring and no JPA annotations**. Benefits:

- **Testable in milliseconds** without a container or a database — see the pure
  unit tests for `Base62ShortCodeGenerator`.
- **Framework decisions stay reversible.** JPA mapping is an implementation
  detail of `repository`, not a property of the model.
- **The model reads as the business**, not as an ORM schema.

The cost is a mapping seam (`UrlEntity ⇄ Url`). We accept it deliberately; see §5.

---

## 4. The `Url` aggregate

`domain/Url.java` is an immutable aggregate with the fields:
`id, originalUrl, shortCode, createdAt, expiresAt (nullable), active, clickCount`.

Design choices worth noting:

- **Two factories, no setters.** `Url.newUrl(...)` mints a fresh, not-yet-persisted
  aggregate (no id, `active`, zero clicks); `Url.reconstitute(...)` rebuilds one
  loaded from storage. The difference between "new" and "loaded" is explicit.
- **`Optional` for genuinely optional state** — `id()` (absent before persistence)
  and `expiresAt()` (absent = never expires).
- **Time is always UTC.** Timestamps are `java.time.Instant`. The domain never
  reads server local time; see §6.

---

## 5. Persistence: schema is the source of truth

### The change-safety stance

The schema is owned by **Flyway**, in `V1__init.sql`, and that file is the
**single source of truth**. The JPA entity is only a _mirror_ of it.

We run Hibernate with `spring.jpa.hibernate.ddl-auto=validate`. At startup,
Hibernate compares `UrlEntity` against the live schema and **fails fast** if they
diverge. Hibernate is never allowed to _create_ or _alter_ tables.

```
Flyway applies V1__init.sql ──▶ live schema
                                    │
UrlEntity (the mirror) ───────────▶ Hibernate `validate`
                                    │
                       match? ──▶ app starts
                       drift? ──▶ app refuses to start  ← intentional
```

Why this matters: a schema/entity mismatch is caught **at boot, in every
environment**, instead of surfacing as a corrupt write or a runtime error in
production. The dedicated test `SchemaValidationMismatchTest` proves the guard
works — it boots `validate` against a table missing `click_count` and asserts the
startup is rejected.

### The mapping seam

`repository/UrlEntity.java` is the JPA `@Entity`. It maps to table `url` and
provides `fromDomain(Url)` / `toDomain()` — **plumbing only, no business rules**.
This is the price of domain purity (§3): the persistence type lives here so the
`Url` model can stay annotation-free.

### Schema shape

`V1__init.sql` defines the core table:

- `url_seq` sequence backs `id`.
- `ux_url_short_code` — **unique index** on `short_code` (uniqueness enforced at
  the database, not just the app).
- `ix_url_short_code_active` — a **partial index** `WHERE active`, sized for the
  hot redirect lookup (resolve an active short code).

`V2__add_idempotency_and_alias.sql` adds the idempotency machinery (see §8):

- `custom_alias` (boolean) — distinguishes a generated code from a caller alias.
- `url_hash` (`VARCHAR(64)`) — SHA-256 of the normalized URL, the idempotency key.
  A fixed-width digest is indexed instead of `original_url` so the unique index
  can never hit btree's row-size limit on long URLs.
- `ux_url_canonical` — a **partial unique index** on `url_hash`
  `WHERE NOT custom_alias AND expires_at IS NULL`: at most one canonical row per
  normalized URL. This is what makes create idempotent and duplicate-free even
  under concurrent identical requests.
- It also steps `url_seq` to increment **by 1** (see "id allocation" below).

### Id allocation (why it's application-owned)

The short code is `Base62(id)`, so the id must be known **before** the row is
inserted. Hibernate snapshots a row's INSERT state at `persist()` time, so a code
assigned *after* persist never reaches the INSERT. We therefore allocate the id
explicitly from `url_seq` (`SELECT nextval`) in `repository/UrlWriter`, set both
the id and its derived code, then persist — one INSERT carrying both. `UrlWriter`
is the single insertion point; it owns this persistence mechanic and nothing else
(no validation, idempotency, or alias decisions — those are in the service).

### The repository port

`repository/UrlRepository` is a Spring Data interface that **expresses intent and
nothing else**:

- `findByShortCode` / `existsByShortCode` — lookup and uniqueness checks,
- `findActiveByShortCode` — the redirect path, active rows only,
- `findCanonicalByUrlHash` — the idempotency lookup (predicate mirrors
  `ux_url_canonical`).

No business logic lives in the repository.

---

## 6. Time is UTC, end to end

A persistent source of bugs in link-expiry logic is mixing time zones. The rule
here: **never rely on server local time.**

- Domain timestamps are `Instant` (an instant on the UTC timeline).
- Columns are `TIMESTAMPTZ`.
- Hibernate is told `hibernate.jdbc.time_zone=UTC`.

The round-trip test persists and reads back to microsecond precision to prove a
value survives the trip unchanged.

---

## 7. Short-code generation

### The one justified abstraction

Most of this codebase avoids speculative interfaces. `ShortCodeGenerator` is the
deliberate exception, because we **already know** the algorithm will change (see
the enumeration trade-off below). Hiding the algorithm behind an interface makes
that future swap a one-line wiring change with zero ripple into callers — that
known, concrete change is what earns the seam.

### Default: sequence → Base62, collision-free by construction

`Base62ShortCodeGenerator` encodes the Postgres sequence id into URL-safe Base62
(`[0-9A-Za-z]`). Because the sequence is unique and Base62 encoding is a
**bijection**, the code is unique too — **no random-and-check loop**.

Versus the common "generate random, `SELECT` to check, retry on clash" approach:

| | random + check | sequence + Base62 |
| --- | --- | --- |
| DB round-trips to mint a code | ≥1 existence check | **0** |
| Behaviour under contention / full keyspace | retries, lock churn | **constant, no retry** |
| Determinism / testability | harder | pure function, trivial |

### The trade-off (and the mitigation)

Sequential ids → **enumerable codes**. An observer can walk `1, 2, 3, …` to
discover every link and infer total volume. That is fine for non-secret links and
a real leak otherwise.

**If enumeration becomes a threat:** keep the collision-free property but break the
ordering — encode a _permuted_ id (a keyed Feistel network or an HMAC-derived
salted mapping) or advance the sequence by a randomized step. Both remain
bijections (still no collisions, still no check-and-retry) but produce unguessable
codes. That change lives entirely inside an alternative `ShortCodeGenerator` —
which is exactly why the interface exists.

### Custom aliases

A caller-supplied alias **bypasses generation** entirely. It is not collision-free
by construction, so uniqueness falls to the DB's `ux_url_short_code` constraint; a
clash is caught in the service and re-thrown as the typed
`AliasAlreadyExistsException` (HTTP 409).

Aliases and generated codes share **one** `short_code` namespace, so they must
never collide. Generated codes stay **≤ 7 characters** (until the id exceeds
`62^7 ≈ 3.5×10^12`); requiring aliases to be **≥ 8 characters** makes the two sets
**disjoint by length** — a generated code can never steal a previously claimed
alias, and we need no extra lookups or retries to guarantee it. The threshold to
revisit (switch to explicit namespacing or a keyed permutation) is documented in
`domain/Aliases.java`.

---

## 8. The HTTP API

Two endpoints, DB-direct (no cache yet — correctness first).

### `POST /api/v1/shorten`

Body: `{ "url", "alias"?, "expiresAt"? }`. Returns `ShortUrlResponse`
(`shortCode`, `shortUrl`, `originalUrl`, `createdAt`, `expiresAt`). **201** when a
row is created, **200** when an idempotent hit returns an existing code.

**Idempotent create.** "Identical" is defined by normalization (§ UrlValidator):
the same `http(s)` URL after lowercasing scheme/host, dropping the default port,
fragment and userinfo, mapping an empty path to `/`, and preserving the query
verbatim. Its SHA-256 is the `url_hash`. For a plain create (no alias, no expiry):

```
normalize → hash → findCanonicalByUrlHash
   found    → return existing (200, created=false)
   not found→ insert canonical row (201, created=true)
```

Under concurrent identical creates both may miss the read, but `ux_url_canonical`
admits only one. The loser catches the integrity violation and re-reads the
winner's row — **exactly one row, same code returned to both, no retry storm**.
Creates *with* an alias or expiry are normal rows and are not deduplicated.

**Input validation & SSRF.** Only `http`/`https` are accepted. The `SsrfGuard`
rejects internal/SSRF-prone hosts — `localhost`, loopback (`127/8`, `::1`),
link-local incl. cloud metadata (`169.254/16`, `fe80::/10`), RFC1918
(`10/8`, `172.16/12`, `192.168/16`), IPv6 ULA (`fc00::/7`), and
`*.internal`/`*.local` — as a typed `UnsafeUrlException` → **400**. The guard is
pure and does **no DNS** (deterministic tests); the "resolve & re-check on every
lookup" hardening for server-side fetch is documented as deferred in the class.

### `GET /{code}` — redirect

**302** to the original URL via the `Location` header. Lookup semantics, made
deliberately distinct:

- unknown code → **404** (`ShortCodeNotFoundException`),
- expired or deactivated → **410 Gone** (`ShortCodeGoneException`).

Read-only and idempotent; safe under concurrency. Click accounting is deferred to
the async-analytics phase so this path stays read-only.

### One error contract

A single `@RestControllerAdvice` (`web/GlobalExceptionHandler`) maps **every**
exception — typed domain exceptions, bean-validation failures, malformed JSON, and
an `Exception` fallback — to one shape:

```json
{ "timestamp", "status", "errorCode", "message", "path" }
```

`errorCode` is a stable machine-readable token (`INVALID_URL`, `UNSAFE_URL`,
`INVALID_ALIAS`, `ALIAS_ALREADY_EXISTS`, `NOT_FOUND`, `GONE`, `VALIDATION_ERROR`,
`MALFORMED_REQUEST`, `INTERNAL_ERROR`). Stack traces and framework exception types
**never** reach the client; unexpected errors are logged server-side with full
detail, and the rejected SSRF host is logged but not echoed back.

---

## 9. Configuration & observability

From `application.yml`:

- **Actuator** exposes `health`, `info`, `prometheus`. Health shows component
  detail (`show-details: always`) with the **db** and **redis** indicators
  enabled — so `/actuator/health` reports `UP` only when both deps are wired.
- **Micrometer → Prometheus** for metrics scraping.
- **springdoc-openapi** serves Swagger UI at `/swagger-ui.html`.
- All connection settings are env-overridable (`SPRING_DATASOURCE_URL`,
  `SPRING_DATA_REDIS_HOST`, `SHORTENER_BASE_URL`, …) so the same image runs
  locally and in compose. `shortener.base-url` (the public host used to build
  returned short links) **fails fast** at startup if blank.

Redis and Bucket4j are wired into the build for the upcoming cache and
rate-limiting work; they are not yet exercised by business logic.

---

## 10. Running & testing

### Local stack

`docker-compose.yml` brings up `postgres:16`, `redis:7`, and the service, each
with a healthcheck; the service `depends_on` both with
`condition: service_healthy`. A multi-stage `Dockerfile` builds with Maven and
runs on a non-root `temurin:21-jre`.

```bash
docker compose up --build
curl localhost:8080/actuator/health     # expect status UP, db + redis components UP
```

### Test strategy

| Test | Kind | Proves |
| ---- | ---- | ------ |
| `Base62ShortCodeGeneratorTest` | pure unit | round-trip, boundaries, distinctness, URL-safety, input validation |
| `AliasAlreadyExistsExceptionTest` | pure unit | typed-exception contract for the alias path |
| `SsrfGuardTest`, `UrlValidatorTest`, `AliasesTest` | pure unit | SSRF denylist per class, normalization + scheme rejection, alias rules |
| `UrlPersistenceTest` | Testcontainers (Postgres) | round-trip in UTC, DB-enforced uniqueness, Flyway applies cleanly, `validate` accepts the mapping |
| `SchemaValidationMismatchTest` | Testcontainers (Postgres) | `validate` **rejects** a deliberately drifted schema |
| `ShortenApiIT` | Testcontainers (Postgres), `*IT` via failsafe | happy path, idempotent re-create (same code, one row), each SSRF class → 400, 404 vs 410, 302 `Location`, error-contract shape |

Three tiers on purpose: pure logic is tested without infrastructure (fast,
always); persistence and the HTTP path are tested against a **real Postgres**,
never an in-memory substitute, so the schema and SQL semantics are the ones we
ship. Integration tests are named `*IT` and run at the `verify` phase via the
**failsafe** plugin (`*Test` unit/slice tests run earlier under surefire).

> **Environment note:** this machine's Docker daemon enforces a minimum API
> version (1.40) above what Testcontainers' bundled docker-java defaults to
> (1.32). The build pins `docker.api.version` (passed to the forked test JVM via
> surefire) so `mvn test` works out of the box. Override with
> `-Ddocker.api.version=...` if your daemon advertises a different range.

---

## 11. Built vs. pending

**Built**
- Project scaffold, packages, compose stack, observability wiring.
- `Url` aggregate + persistence with `ddl-validate` change-safety.
- `ShortCodeGenerator` + collision-free Base62 default.
- **Create + redirect endpoints**: idempotent create, SSRF-aware validation,
  custom aliases, 404/410 lookup semantics, one global error contract.

**Pending**
- **Redirect cache** (Redis) on the hot path — currently DB-direct.
- **Async analytics** (click counting) via in-app async.
- **Rate limiting** with Bucket4j over Redis.
- **Cross-cutting**: structured logs with a correlation id; the Redis-down
  degrade path; the documented "no Kafka until X" scale threshold.
- **`orchestrator-service`** and delivery scenarios.

---

## 12. Decision index

Quick reference to the load-bearing decisions and where to study each:

| Decision | Rationale lives in |
| -------- | ------------------ |
| Domain stays framework-free | this doc §3; `domain/package-info.java` |
| Schema owned by Flyway, app runs `validate` | this doc §5; `V1__init.sql` header |
| Idempotency via `url_hash` + partial unique index | this doc §5, §8; `V2` header |
| App-allocated ids (code = Base62(id) before insert) | this doc §5; `UrlWriter` Javadoc |
| Sequence + Base62 over random + check | `Base62ShortCodeGenerator` Javadoc; §7 |
| Exactly one strategy interface | `ShortCodeGenerator` Javadoc; §7 |
| Alias ≥ 8 chars → disjoint from generated codes | `Aliases` Javadoc; §7 |
| SSRF denylist, DNS-free and pure | `SsrfGuard` Javadoc; §8 |
| One error contract, no leaked traces | `GlobalExceptionHandler`; §8 |
| UTC everywhere | this doc §6 |
| Pin Docker API version for tests | this doc §10; `pom.xml` property comment |
