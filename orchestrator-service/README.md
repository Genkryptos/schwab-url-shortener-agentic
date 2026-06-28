# orchestrator-service

A generic, governed **workflow execution engine** that coordinates the SDLC over the URL shortener
(`requirements → design → implementation → (testing ∥ documentation) → release-readiness`). The
engine is domain-agnostic; the SDLC graph and the LLM-backed stages are just one wiring of it.

The design priority is **bounded autonomy**: stages execute automatically, but governance (gates,
retries, rollback, policy, human approval) is explicit, and every transition is recorded in an
append-only audit trail.

## Architecture

Dependencies point inward; the engine core has **zero Spring dependencies** and is unit-tested with
fake stages.

```
infrastructure  (Spring, Redis, HTTP)   AnthropicLlmClient, RedisStateStore, ConsoleApprovalProvider
      │  depends on
engine.execution / stages / workflow    WorkflowEngine, LLM stages, SdlcWorkflow
      │
engine.governance / policy / graph      gates, RetryPolicy, Fallback, PolicyEngine, DependencyGraph
      │
engine.domain                           Stage, WorkflowContext, DecisionLog, StageResult  (no framework)
```

- **`StateStore`** is a port: `InMemoryStateStore` for tests, `RedisStateStore` for runtime
  restart-survival. The engine never imports Redis.
- **`LlmClient`** is a port: stages depend on the interface; `AnthropicLlmClient` is the only HTTP
  detail, swappable with a fake in tests.
- **`ApprovalProvider`** is a port: `ApprovalConfig` selects `ConsoleApprovalProvider` (human TTY),
  `AutoApprovalProvider` (`APPROVAL_MODE=auto`), or `FailFastApprovalProvider` (non-interactive, no
  auto) at startup; tests inject a lambda. See [Approval modes](#approval-modes-interactive-vs-non-interactive).

## Core model

| Concept | Responsibility |
|---|---|
| `Stage` | Unit of work: `dependsOn`, entry/exit gates, retry policy, fallback, approval gate, `execute`, `compensate`. |
| `DependencyGraph` | Validates acyclicity + reference completeness at construction (typed exceptions); exposes deterministic topological **waves** for parallelism. |
| `WorkflowContext` | Immutable cross-stage state. Every `put` appends a snapshot to an **append-only lineage** so history is reconstructable, never overwritten. |
| `DecisionLog` / `DecisionEvent` | Append-only, structured record of every transition (entered, completed, failed, retrying, fallback, rollback, safe-stop, approval, policy, compensation-failed). |
| `WorkflowEngine` | Drives the graph wave-by-wave under governance. |

## Failure & concurrency semantics

- **Entry gate** blocked → stage skipped, workflow continues. **Exit gate** rejected → treated as a
  stage failure (compensation + rollback).
- **Retries**: only `RetryableException` is retried, with bounded exponential back-off
  (`maxAttempts`, counted and logged). Explicit `StageResult.Failure` and other exceptions are
  non-retryable and go straight to fallback.
- **Fallback**: a defined alternate path when retries are exhausted (`Success` continues the
  workflow; `Failure` triggers rollback).
- **Rollback**: completed stages are compensated in **reverse** completion order. Idempotent —
  each `compensate()` runs at most once per run. A `compensate()` that throws is recorded as
  `COMPENSATION_FAILED` and the sweep continues (never silently swallowed).
- **Safe-stop**: a cooperative kill switch checked before each wave. The active stage completes
  first; outcome is `SAFE_STOPPED`, distinct from `STAGE_FAILED`, and context is preserved.
- **Parallel waves**: stages with no intra-wave dependency run concurrently on virtual threads.
  Per-branch contexts merge deterministically (alphabetical by stage id) at the join; a failing
  branch — including one that throws unexpectedly — propagates to rollback without deadlock
  (`allOf().join()` is bounded by stage completion).
- **Human approval** is handled only on sequential (single-stage) waves. An approval gate on a
  stage that lands inside a parallel wave is rejected as a misconfiguration (fail fast), because
  concurrent human approval over a single channel is unsound.

## Policy guardrails

A composable `PolicyEngine` (list of `PolicyRule` objects, not an if-chain) enforces guardrails in
**two complementary phases**. Shipped rules:

- `NoSecretInContextRule` — blocks secret-shaped keys/values (password/secret/private-key, AWS
  access-key / PEM patterns) leaking into the shared context. **Context-wide, evaluated
  pre-execution** before each stage runs.
- `ArtifactPathAllowlistRule` — blocks artifact write targets outside the allow-listed path prefix
  (`docs/scenarios`).
- `ArtifactContentLintRule` — blocks dangerous artifact content (`Runtime.exec`, `ProcessBuilder`,
  `rm -rf`, template injection, `eval(`, `os.system(`).

The two artifact rules are `ArtifactScopedRule`s, evaluated **post-execution on each producing
stage's OWN artifact** — before that stage's output merges into the shared context or is persisted.
Each producer publishes its artifact under a **per-stage namespaced key**
(`artifact.content.<stageId>` / `artifact.path.<stageId>`), so in the `testing ∥ documentation`
parallel wave the two concurrent producers can't overwrite a single shared key: every produced
artifact is linted regardless of wave position, and a violation fails *that* stage into the normal
rollback path. (An earlier design checked only a *successor* stage's view of one shared key, which
let a peer branch's clean artifact shadow a dangerous one in the parallel wave — post-execution
per-stage evaluation closes that lint shadow.)

Violations are audited with the offending stage id, the rule name, and the reason (`POLICY_VIOLATED`).
Proven by `PolicyEngineTest` (rules + pre/post evaluation) and `ScenarioRunnerTest` (the parallel-wave
producer test: a dangerous documentation artifact is blocked and never persisted).

## LLM stages

`LlmTestingStage` and `LlmDocumentationStage` carry intent + constraints + acceptance criteria in
the prompt; the response is an artifact validated by the stage's **exit gate** before it may pass.
Failed validation routes into the retry/fallback path.

### Providers (selectable by config)

Stages depend only on the `LlmClient` port. Three providers are wired behind it; switching is a
one-line config change (`llm.provider`, or the `LLM_PROVIDER` env var) — the engine and stages are
untouched. `LlmClientFactory` resolves the provider to an adapter with its own config block; the key
for each provider comes from **its own env var only** (validated at startup — selecting a provider
whose key var is unset fails fast).

| `llm.provider` | Adapter | Base URL | Key env var |
| -------------- | ------- | -------- | ----------- |
| `anthropic` (default) | `AnthropicLlmClient` | `https://api.anthropic.com/v1/messages` | `ANTHROPIC_API_KEY` |
| `openai` | `OpenAiCompatibleLlmClient` | `https://api.openai.com/v1` | `OPENAI_API_KEY` |
| `openrouter` | `OpenAiCompatibleLlmClient` | `https://openrouter.ai/api/v1` | `OPENROUTER_API_KEY` |

```bash
LLM_PROVIDER=openai     OPENAI_API_KEY=...     ./run greenfield
LLM_PROVIDER=openrouter OPENROUTER_API_KEY=... ./run greenfield   # + optional OPENROUTER_HTTP_REFERER / OPENROUTER_X_TITLE
```

Only **two** adapters exist: OpenAI and OpenRouter share the OpenAI wire format, so OpenRouter reuses
`OpenAiCompatibleLlmClient` and differs only in config (base URL, key var, optional `HTTP-Referer` /
`X-Title` ranking headers). Each provider's `model` is set in its config block and is authoritative.

**Schema mapping (common `LlmRequest` → provider):**
- *Anthropic* — system prompt is a top-level `system` field, user prompt is the single
  `messages:[{role:user}]`, `max_tokens` required; auth `x-api-key` + `anthropic-version`; response
  text `content[0].text`.
- *OpenAI-compatible* — system + user are `messages` entries (`role:system` / `role:user`), `model`
  + `max_tokens` in the body, `POST {base-url}/chat/completions`; auth `Authorization: Bearer`;
  response text `choices[0].message.content`.

**Security (both adapters)**: the key value is never held in a field — resolved at call time via a
supplier, used only for the outbound auth header, never logged, never in an exception message. A 4xx
response body is discarded (no cause chained). A provider HTTP failure becomes a typed `LlmException`
(never a raw 5xx) and routes to the stage's fallback. Transport (shared `LlmHttp`) has connect/read
timeouts and bounded retries — 4xx not retried, 5xx/IO retried with backoff.

## Governed scenarios

Three runnable workflows drive the shortener through the governed DAG, each emitting its artifact
set + audit trace + metrics under `docs/scenarios/<name>/`:

```bash
cp -n .env.example .env     # then edit .env: set LLM_PROVIDER + the matching <PROVIDER>_API_KEY
./run greenfield         # build the create + redirect core
./run brownfield         # add the Redis cache
./run ambiguous          # "add analytics" — a deliberately under-specified request
```

`./run` auto-loads `.env` (gitignored) and exports it for the run — Spring Boot does not read `.env`
natively, so this is the bridge. Keys live in env vars only (never in `application.yml`, which is
committed). You can skip `.env` and just `export <PROVIDER>_API_KEY=...` in your shell instead.

### How the three differ

All three run the **same DAG** — `requirements → design → implementation → (testing ∥ documentation)
→ release-readiness` — and the same governance (gates, retries, approval, audit). What differs is
**which stage carries a scenario-specific acceptance gate, and what it enforces** (validated via the
exit-gate/retry path, not just prose):

| Scenario | Requirement driven | Gated stage | What the validator enforces (the diff) |
| -------- | ------------------ | ----------- | -------------------------------------- |
| **greenfield** | build the create + redirect core (well-defined) | baseline | requirements/design/implementation reference shorten + redirect + the HTTP endpoints |
| **brownfield** | add the Redis cache (enhancement) | **design** | **codebase reasoning** — impacted modules + data flows + cache invalidation points, *before* implementation runs |
| **ambiguous** | "add analytics" (under-specified) | **requirements** | **ambiguity resolution** — surface click definition, bot handling, real-time vs batch, referrer granularity + a normalized spec with explicit assumptions, *before* anything downstream |

So greenfield is the baseline happy path; brownfield adds a gate on **design** (you can't implement
against an existing system without reasoning about it); ambiguous adds a gate on **requirements**
(you can't proceed on a vague ask without normalizing it). If a stage's artifact misses its criteria
you'll see `STAGE_RETRYING` in the audit trace, and on repeated failure `FALLBACK_ATTEMPTED`.

Each run writes `artifacts/<key>.md` per produced output, `audit-trace.txt` (the reconstructable
event log), and `metrics.txt` (the reliability summary) — all derived from the one run, so they
reconcile. `ScenarioCatalog` builds the DAGs; `ScenarioRunner` executes and persists. Scenario
stages are declared with the reusable `LlmArtifactStage` (prompt + acceptance-criteria validator).

## Dynamic re-planning on upstream change

When an upstream artifact changes after downstream stages have already run, `WorkflowEngine.replan`
takes the prior run's context + log and the changed stage id(s), marks **only** their transitive
dependents stale, and re-executes exactly that subset — under the same entry/exit gates, approvals,
policy, retry and rollback. Unaffected stages keep their prior outputs and are never re-run.

- **Change-detection** is automatic: `StalenessDetector.changedStages(prior, current)` diffs two
  contexts and attributes each changed key to the stage that originally produced it (via the prior
  lineage), so the engine derives the changed set itself — `replan(graph, prior, current, log)`. A
  caller may still name the changed stage(s) explicitly via the `Set<String>` overload.
- **Staleness** is computed by `DependencyGraph.transitiveDependents(...)`, a BFS over the *existing*
  dependency edges — no separate graph. The changed (seed) stages are excluded (their new artifact
  is the trigger, not work to redo). Bounded by graph size.
- **Re-execution** reuses the same wave-driven driver as `run`, filtered to the stale set, so all
  governance applies identically on re-run.
- **Audited distinctly**: a single `REPLAN_TRIGGERED` event (naming the changed → stale sets) plus a
  `STAGE_STALE` event per affected stage, appended to the preserved prior log so the full history
  (initial run + re-plan) stays reconstructable.

**Scope:** change-detection, staleness-marking, and automatic re-execution are all implemented and
tested. Detection operates on the workflow context (the engine's source of truth); mapping an
external artifact edit (e.g. a file on disk) into a changed context value is the integration
boundary left to the caller — the engine intentionally owns no filesystem-watching policy.

## Reliability metrics & audit trail

The `DecisionLog` is the **single source of truth**. Every transition — entered, completed, failed,
skipped, retry, fallback, rollback start/compensate, compensation-failure, safe-stop, approval
requested/granted/rejected, policy violation — is recorded with a timestamp and the run id, and the
whole log is persisted (Redis) per wave boundary, so any run is fully reconstructable after the fact.

`WorkflowMetrics.from(runId, log)` is a **pure function of the log** (no engine-side counters that
could drift): success rate, retry/fallback/rollback counts, end-to-end latency, and MTTR (mean of
recovery episodes — each retried-then-completed stage, plus the rollback sweep). `WorkflowResult`
exposes `metrics()` for convenience, and `AuditReport.render(runId, log)` prints a human-readable
trace + metrics summary (emitted automatically on each `run-sdlc`). Because the trace and the
numbers come from the same log, they always reconcile.

```
=== Audit trace: sdlc-... ===
  00:00:00.000  STAGE_ENTERED          requirements
  ...
=== Metrics: sdlc-... ===
  stages: entered=6 completed=6 failed=0 skipped=0
  success rate: 100.0%
  retries=0 fallbacks=0 rollbacks=0 compensationFailures=0
  policyViolations=0 approvals(granted/rejected)=1/0 safeStopped=false
  end-to-end latency: 1.234s
  MTTR: n/a
```

Metrics are derived on demand rather than separately persisted — keeping a single source of truth.
A one-shot export to Micrometer/actuator (the dependency is already present) would be the next step
if these need to be scraped; it must derive from the log, not live counters.

## Build & run

Requires **JDK 21** (the build enforces it; SpotBugs breaks on newer JDKs). Docker is required for
the Redis integration test.

```bash
# from orchestrator-service/
mvn verify                      # unit tests + Redis Testcontainers IT + Spotless + SpotBugs

# run the SDLC workflow end-to-end (calls the Anthropic API; prompts for approval on the CLI)
export ANTHROPIC_API_KEY=sk-ant-...
mvn spring-boot:run -Dspring-boot.run.arguments=run-sdlc
```

Without the `run-sdlc` argument the app starts, initializes the engine, and exits the runner
(useful for a smoke check). Redis connection defaults to `localhost:6379`
(`REDIS_HOST` / `REDIS_PORT` to override).

**Via Docker** (one-shot, shares the stack's Redis — from the repo root):

```bash
cp -n orchestrator-service/.env.example orchestrator-service/.env   # LLM_PROVIDER + the key
docker compose up -d redis
docker compose --profile orchestrator run --rm orchestrator greenfield
```

It is a profiled service, so plain `docker compose up` never starts it; outputs are bind-mounted to
`docs/scenarios/`. How the release approval is satisfied depends on the runtime — see
[Approval modes](#approval-modes-interactive-vs-non-interactive) below. The shipped
`orchestrator-service/.env.example` sets `APPROVAL_MODE=auto`, so a container run auto-approves
(audited as a machine) rather than waiting on a `[y/N]` prompt; drop `APPROVAL_MODE` and attach a TTY
for the interactive human gate.

### Approval modes (interactive vs non-interactive)

`release-readiness` requires approval. How it's satisfied depends on the runtime:

| Runtime | Behaviour |
| ------- | --------- |
| TTY present (`docker compose run`, a terminal) | **Human gate** — prompts `[y/N]` on stdin (default). |
| Non-interactive + `APPROVAL_MODE=auto` | **Auto-approves**, audited as `non-interactive-auto-approver` (a machine, never a human). |
| Non-interactive + no `APPROVAL_MODE` | **Fails loudly** with guidance — it does *not* silently safe-stop as if a human rejected. |

So for CI / non-interactive runs, set `APPROVAL_MODE=auto` (in `orchestrator-service/.env` or
`-e APPROVAL_MODE=auto`):

```bash
APPROVAL_MODE=auto docker compose --profile orchestrator run --rm -T orchestrator greenfield
```

The audit trail distinguishes the two: a human approval logs `approver=<os-user>`; the auto-approver
logs `approver=non-interactive-auto-approver`. The provider is chosen at startup
(`ApprovalConfig`) — the engine and stages are unaware.

## Testing

Unit tests use fake stages, fake `LlmClient`, injected `Sleeper`/`ApprovalProvider` — deterministic,
no network, no `Thread.sleep` races. `RedisStateStoreIT` and `AnthropicLlmClientTest` cover the
infrastructure edges (real Redis round-trip; in-process HTTP mock proving env-only key + no key in
logs + no 4xx body leak).

## When I'd add X (deliberately not built yet)

- **Kafka / a durable queue**: not needed at this scale — a single CLI run drives one workflow.
  Introduce it when workflows must be distributed across workers or survive process loss mid-stage
  (today a crash mid-wave loses that wave; state is persisted per wave boundary).
- **Redis TTL / eviction**: workflow state currently persists indefinitely. Add expiry once
  retention requirements exist or state volume grows.
- **Incremental decision-log persistence**: `DecisionLog.append` and per-wave `save` re-copy/
  re-serialize the full history each step (O(n²)). Fine for small DAGs; switch to append-only
  persistence if workflows get long.
- **A non-CLI approval channel** (Slack/webhook): the `ApprovalProvider` port already allows it.
```
