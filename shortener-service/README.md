# shortener-service

A production-minded URL shortener: create short links, redirect, see click stats,
and soft-delete. Spring Boot 3 / Java 21, PostgreSQL as the system of record,
Redis as a redirect cache, and in-app async for click analytics.

This README is the practical guide — purpose, how to run it, every endpoint, and
the design decisions with their trade-offs. For the deeper "why", see
[../docs/architecture.md](../docs/architecture.md).

---

## What it does

- **Shorten** a URL → a short code (Base62 of a DB sequence id), or a custom alias.
- **Redirect** `GET /{code}` → `302` to the original URL (served from a Redis cache).
- **Stats** per code: total clicks, last access, top referrers.
- **Soft-delete** a code (keeps history; stops resolving).
- Hardened: idempotent create, SSRF-safe input, one error contract, per-IP rate
  limiting, OpenAPI docs, Prometheus metrics, JSON logs with a correlation id.

---

## Architecture (at a glance)

```
                                 HTTP clients
                                      │
   CorrelationIdFilter ──▶  ┌─────────▼──────────┐
   RateLimitInterceptor ──▶ │  web   controllers │  HTTP ⇄ use cases, DTO validation,
   (POST /shorten only)     │        + error adv.│  one error contract. No logic.
                            └─────────┬──────────┘
                                      │
                            ┌─────────▼──────────┐
                            │ service  use cases │  idempotency, validation orchestration,
                            │          + tx      │  cache-aside, soft delete. Business logic.
                            └──┬────────┬─────┬──┘
                  ┌────────────┘        │     └────────────┐
        ┌─────────▼────────┐   ┌────────▼───────┐   ┌──────▼───────────────┐
        │ domain (pure)    │   │ cache          │   │ repository           │
        │ Url, Base62 code │   │ RedirectCache  │   │ JPA entities, ports, │
        │ SsrfGuard, etc.  │   │ (Redis│No-op)  │   │ UrlWriter            │
        └──────────────────┘   └───────┬────────┘   └──────────┬───────────┘
                                       │                        │
   analytics: redirect ─record─▶ [bounded queue] ─worker─▶ repository ─▶ PostgreSQL
              (off the hot path, reject-on-full)                        ▲   (system of record)
                                       │                                │
                                     Redis ◀───────── cache + rate-limit bucket store
```

Dependencies point inward; the `domain` package has **no** Spring/JPA imports.
Full layering rules: [../docs/architecture.md §3](../docs/architecture.md).

---

## Design decisions (rationale & trade-offs)

### Short codes: sequence + Base62 (not random + collision-check)
The id comes from a Postgres sequence; Base62 encoding is a bijection, so codes
are **unique by construction**. **Why:** no existence-check round-trip and no
retry loop under contention — minting a code is a pure function. **Trade-off:**
codes are **enumerable** (`1, 2, …`), which leaks volume and allows scraping.
**Mitigation when needed:** encode a *permuted* id (keyed Feistel / HMAC salt) or
a randomized step — still collision-free, now unguessable — by swapping the
`ShortCodeGenerator` implementation.

### Redirect caching: cache-aside (not write-through)
Reads dominate and tolerate a tiny staleness window. **Cache-aside** keeps the
cache off the write path entirely (create never touches Redis) and makes Redis
strictly optional. **Why not write-through:** it would couple every create to
Redis and add a failure mode to the write path for no real benefit here.
**Trade-off:** a cold-start *thundering herd* is possible (see Reliability), and
deletes must explicitly evict. Correctness is invariant to cache state: we only
cache rows the DB has confirmed active+unexpired, with TTL bounded to the
remaining expiry, so a hit can never serve a stale/expired URL.

### Async analytics: loss semantics
Clicks are recorded on a **bounded in-app queue** drained by a single worker, so
recording is off the redirect's critical path. **Overflow policy: reject
(drop-newest)** — a full queue drops the incoming event (counted + metered),
never blocking the redirect. **Loss semantics:** this is best-effort in-memory
buffering — on a hard crash (or shutdown past the drain window) queued events are
**lost**. That is an accepted trade-off for analytics; the source of truth for
links (Postgres) is never at risk.

### Idempotency
`POST /shorten` with the same URL (and no alias/expiry) returns the existing code,
**no duplicate row**. "Same" = the *normalized* URL (lowercased scheme/host,
default port/fragment/userinfo dropped, empty path → `/`, query preserved), keyed
by its SHA-256. A **partial unique index** guarantees one canonical row even under
concurrent identical creates — the loser of the race re-reads the winner's row, so
there's no duplicate and no retry storm.

### Redis-down degradation
Every Redis call is wrapped: a failure is treated as a cache miss and the request
is served from Postgres — a redirect **never 5xx's** on a cache outage. The outage
is logged **WARN once** (not per request) and recovery logged once. Verified by a
test that starts a real Redis, **stops it**, and asserts redirects still 302.

### Why not Kafka (yet)
At single-instance scale, Postgres + Redis + in-app async is the right amount of
infrastructure. A durable log (Kafka) earns its place when going **multi-instance**
makes per-node click buffering lossy on crash and counter contention real, or when
analytics throughput outgrows synchronous DB writes. The seam is already there:
swap `ClickEventSink` for a Kafka producer with a separate consumer that owns
aggregation — the redirect path doesn't change.

### Rate-limit key choice
`POST /shorten` is limited per **client IP** (`getRemoteAddr()`), default
**20/min** → `429` + `Retry-After`. **Why IP:** there's no auth yet, so it's the
only client identity available. **Trade-off / caveat:** behind a proxy or load
balancer `getRemoteAddr()` is the *proxy's* address (everyone shares one bucket) —
there you must key off a trusted `X-Forwarded-For`/`Forwarded` header or, better,
the authenticated principal. Limiter state is **per-instance**; see Reliability.

### Authorizing delete & stats: per-URL management token
`DELETE /api/v1/urls/{code}` and `GET …/stats` are **gated by a per-URL capability
token**, not a user account. **Why:** sequential Base62 codes make enumeration
trivial, so *without* this gate an unauthenticated soft-delete **would be** an
anonymous, irreversible takedown (and stats **would** leak click data) — which is
exactly what the token closes. **Why not Spring Security:** it isn't on the
classpath and full auth/identity is overkill for this prototype — a per-resource
capability is the right-sized fix.

- **Create** mints a 256-bit token (`ManagementToken`, base64url), stores only its
  **SHA-256 hash** on the row (migration `V4`), and returns the **plaintext once**
  in the 201 response (`managementToken`) — never logged, never stored, never
  returned again (idempotent 200s omit it).
- **Delete/stats** require the token in the `X-Management-Token` header; the
  presented token is hashed and **constant-time** compared to the stored hash.
  Missing → `401 UNAUTHORIZED`, wrong → `403 FORBIDDEN`, via the standard contract.
- **Legacy rows** (created before `V4`) have a null hash and are therefore **not
  manageable** via these endpoints — acceptable for a fresh demo DB.
- **Trade-offs / when I'd go further:** the token is bearer (whoever holds it can
  manage); there's no rotation or re-activation. For production, move to an
  authenticated principal (owner) or add token rotation + an audit log of
  management actions.

---

## Quickstart

**Easiest — `make app-up` from the repository root.** It starts Docker if needed, builds the images,
brings up Postgres 16 + Redis 7 + the service, waits for health, and prints the URLs. See the
[root README "Running it with `make`"](../README.md#running-it-with-make) section for the full target
list, the host-port story, and prerequisites.

```bash
make app-up                       # build + start the stack, wait healthy, print URLs
curl -s localhost:8080/actuator/health
```

Or drive Compose directly (also from the **repository root**):

```bash
docker compose up --build
# wait for health to be UP (db + redis wired)
curl -s localhost:8080/actuator/health
```

Service on `:8080` by default (override with `SHORTENER_HOST_PORT`; `make app-up` prints the actual
mapped URL). API docs at <http://localhost:8080/swagger-ui.html>.

---

## Endpoints (curl)

```bash
# Create (201 new, 200 idempotent). Optional: "alias" (8–16 chars), "expiresAt" (ISO-8601 UTC).
# The 201 response includes a one-time "managementToken" — SAVE IT; it is required to
# delete the URL or view its stats, and is never shown again (only its hash is stored).
curl -i -X POST localhost:8080/api/v1/shorten \
  -H 'Content-Type: application/json' \
  -d '{"url":"https://example.com/some/long/path?ref=newsletter"}'
# → 201, body: {"shortCode":"3k","shortUrl":"http://localhost:8080/3k","managementToken":"<save-this>", ...}

# Redirect (302 to the original URL; pass a Referer to populate top-referrers) — no token needed
curl -i -H 'Referer: https://news.example/article' localhost:8080/3k
# → 302, Location: https://example.com/some/long/path?ref=newsletter

# Stats (requires the management token)
curl -s -H 'X-Management-Token: <save-this>' localhost:8080/api/v1/urls/3k/stats
# → {"clickCount":1,"lastAccessedAt":"...","createdAt":"...","topReferrers":[...]}
# Without/with a wrong token → 401 UNAUTHORIZED / 403 FORBIDDEN

# Soft-delete (requires the management token; 204, code then resolves to 410 Gone)
curl -i -X DELETE -H 'X-Management-Token: <save-this>' localhost:8080/api/v1/urls/3k

# Error contract example (SSRF-prone target → 400)
curl -s -X POST localhost:8080/api/v1/shorten \
  -H 'Content-Type: application/json' -d '{"url":"http://169.254.169.254/"}'
# → {"timestamp":"...","status":400,"errorCode":"UNSAFE_URL","message":"...","path":"/api/v1/shorten"}

# Custom metrics
curl -s localhost:8080/actuator/prometheus | grep shortener_
```

---

## Smoke test (manual end-to-end check)

A quick way to verify a running stack covers every critical path. Set the base URL to your host
port (default `8080`; use your `SHORTENER_HOST_PORT` if you overrode it, e.g. `8081`):

```bash
BASE=http://localhost:8080

curl -s $BASE/actuator/health | python3 -m json.tool          # status UP (db + redis)

# create → 201, then capture BOTH the code and the one-time management token
CREATE=$(curl -s -X POST $BASE/api/v1/shorten -H 'Content-Type: application/json' \
  -d '{"url":"https://example.com/manual-test"}')
CODE=$(echo "$CREATE"  | python3 -c "import sys,json;print(json.load(sys.stdin)['shortCode'])")
TOKEN=$(echo "$CREATE" | python3 -c "import sys,json;print(json.load(sys.stdin)['managementToken'])")

curl -s -o /dev/null -w "idempotent=%{http_code}\n" -X POST $BASE/api/v1/shorten \
  -H 'Content-Type: application/json' -d '{"url":"https://example.com/manual-test"}'   # 200 (same URL, no token)
curl -si $BASE/$CODE | grep -iE "^HTTP|^location"                                       # 302 + Location (no token)
curl -s -H "X-Management-Token: $TOKEN" $BASE/api/v1/urls/$CODE/stats | python3 -m json.tool  # 200
curl -s -o /dev/null -w "stats_no_token=%{http_code}\n" $BASE/api/v1/urls/$CODE/stats   # 401

# error contract
curl -s -X POST $BASE/api/v1/shorten -H 'Content-Type: application/json' -d '{"url":"not-a-url"}'                       # 400 INVALID_URL
curl -s -X POST $BASE/api/v1/shorten -H 'Content-Type: application/json' -d '{"url":"http://169.254.169.254/"}'         # 400 UNSAFE_URL
curl -s -X POST $BASE/api/v1/shorten -H 'Content-Type: application/json' -d '{"url":"https://x.com","alias":"mylink123"}'  # 201, repeat → 409 ALIAS_ALREADY_EXISTS

# management token gates delete: no token → 401, wrong token → 403, correct → 204
curl -s -o /dev/null -w "delete_no_token=%{http_code}\n" -X DELETE $BASE/api/v1/urls/$CODE                 # 401
curl -s -o /dev/null -w "delete_wrong=%{http_code}\n"    -X DELETE -H "X-Management-Token: nope" $BASE/api/v1/urls/$CODE  # 403
curl -s -o /dev/null -w "delete=%{http_code}\n" -X DELETE -H "X-Management-Token: $TOKEN" $BASE/api/v1/urls/$CODE         # 204
curl -s -o /dev/null -w "after=%{http_code}\n" $BASE/$CODE                              # 410
curl -s -o /dev/null -w "unknown=%{http_code}\n" $BASE/zzzzzz                           # 404

# rate limit (default 20/min/IP) → first 20 pass, rest 429
for i in $(seq 1 25); do
  curl -s -o /dev/null -w "%{http_code} " -X POST $BASE/api/v1/shorten \
    -H 'Content-Type: application/json' -d "{\"url\":\"https://example.com/rl-$i\"}"
done; echo
```

Expected results:

| Check | Expected |
| ----- | -------- |
| health | `UP` (db + redis `UP`) |
| create | `201` with a one-time `managementToken`; idempotent re-create → `200`, token omitted |
| redirect | `302` + `Location:` original URL (no token) |
| stats | with token → `200`; missing token → `401`; wrong token → `403` |
| invalid URL / SSRF | `400` `INVALID_URL` / `400` `UNSAFE_URL` |
| duplicate alias | `409` `ALIAS_ALREADY_EXISTS` |
| soft-delete | missing token → `401`, wrong → `403`, correct → `204`; code then resolves to `410 Gone` |
| unknown code | `404` |
| rate limit | `201`×20 then `429` (with the standard error contract) |

Every failure path returns the one error contract `{timestamp, status, errorCode, message, path}`.
The `shortUrl` field shows the configured `shortener.base-url` (default `:8080`), independent of the
host port mapping — the service and redirects work on whatever host port you published.

---

## Running the tests

**Requires JDK 21** (the project's target; static analysis can't read newer JDK
runtime classes — the build enforces this and fails fast otherwise) and a running
**Docker** (Testcontainers spins up real Postgres/Redis).

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)     # macOS
mvn -pl shortener-service verify                      # unit + integration + Spotless + SpotBugs
```

- **Unit** (no Spring): code generation, SSRF guard, URL normalization, alias rules.
- **Integration** (`*IT`, Testcontainers): API, idempotency, cache (incl. a real
  Redis-down test), analytics, rate limiting, observability, and concurrency.
- **Static analysis**: Spotless (format/hygiene) and SpotBugs both fail the build
  on violation.

> If your daemon advertises a different Docker API range, override with
> `-Ddocker.api.version=<x.y>`.

---

## Reliability & Scaling

### Observed concurrency behavior
`RedirectConcurrencyIT` releases **50 threads at once** (via a latch) against one
hot code on real Postgres + Redis and asserts, deterministically:

- **Zero errors** — every concurrent redirect returns `302`.
- **Cache-aside is stable under contention** — once the code is warm, the entire
  burst is served from Redis with **no additional DB lookups** (verified with a
  repository spy): no duplicate-load, no thrash.
- **Click accounting is eventually consistent, exactly once** — after the async
  queue drains, the click count equals the number of redirects (warm-up + 50),
  matching the documented async model.

**Cold-start caveat:** cache-aside has a brief *thundering-herd* window — if many
requests for a brand-new code arrive before the first populates the cache, each
misses and loads the DB once. It self-heals as soon as the cache is warm. At scale,
mitigate with request coalescing (singleflight) or short-TTL negative caching.

### Horizontal scale (what changes when you add instances)
The app is **stateless** (no session/in-JVM source of truth), so you can run many
instances behind a load balancer. Two pieces of state are currently per-instance
and are the explicit next steps for multi-instance correctness:

| Concern | Today (single instance) | At horizontal scale |
| ------- | ----------------------- | ------------------- |
| Redirect cache | Redis (already shared) | unchanged; consider singleflight for cold-key herds |
| Rate limiting | in-memory bucket per instance | back Bucket4j with a **shared store** (`bucket4j-redis`); also bounds memory via key TTL |
| Click analytics | in-app queue → DB (per-node, lossy on crash) | publish to a **durable log (Kafka)**; a consumer owns aggregation — swap `ClickEventSink` |
| Rate-limit key | client IP | trusted `X-Forwarded-For` / authenticated principal behind a proxy |
| System of record | single Postgres | read replicas for redirects/stats; partition/shard if write volume demands |

None of these require touching the redirect/create paths — the seams
(`RedirectCache`, `ClickEventSink`, the Bucket4j store, the rate-limit key
function) are already in place.

---

## Configuration

All under `shortener.*` in `application.yml`, env-overridable:

| Property | Default | Meaning |
| -------- | ------- | ------- |
| `shortener.base-url` | `http://localhost:8080` | host used to build returned short links (fails fast if blank) |
| `shortener.cache.enabled` / `.ttl` | `true` / `1h` | redirect cache on/off; max cache TTL (effective = min(ttl, time-to-expiry)) |
| `shortener.analytics.queue-capacity` | `10000` | bounded click queue size (overflow drops newest) |
| `shortener.rate-limit.enabled` / `.capacity` / `.period` | `true` / `20` / `1m` | per-IP limit on `POST /shorten` |

Datasource/Redis use the standard `SPRING_DATASOURCE_*` / `SPRING_DATA_REDIS_*`
variables.
