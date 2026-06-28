# Final summary

## What this is (in one paragraph)

A URL shortener (`shortener-service`) plus a **governed agentic SDLC engine**
(`orchestrator-service`) that plans and drives delivery of it. The orchestrator is a generic,
framework-free workflow engine — a typed DAG of stages run under explicit governance (entry/exit
gates, bounded retries, fallback, reverse-order rollback, safe-stop, policy guardrails, and an
approval gate — human, or an audited auto-approval for non-interactive runs) with an append-only
audit trail from which reliability metrics are derived. LLM-backed
stages do real SDLC work (testing, documentation, design/requirements reasoning) behind a port, and
their artifacts are **validated against acceptance criteria** before a stage may pass.

## Plan & rationale

Built in the prescribed order: **Part 1 (product) → Part 2 (orchestrator)**, and within Part 2,
**generic engine → governance → LLM** — the LLM was never wired before governance was tested. The
rationale throughout: keep the engine a plain-Java core (testable in milliseconds with fake stages),
push every framework/infrastructure concern behind a port, and make governance explicit and audited
rather than incidental. See [architecture.md](architecture.md) Part 2 for the model and the
requirement-4 capability → code mapping table.

## Artifacts (deliverables)

- **`shortener-service`** — the product (web · service · domain · repository · cache · analytics ·
  ratelimit · config). Architecture: [architecture.md](architecture.md) Part 1.
- **`orchestrator-service`** — the engine, governance, LLM stages, scenarios, CLI. README:
  [orchestrator-service/README.md](../orchestrator-service/README.md).
- **Three governed scenarios** — `./run <greenfield|brownfield|ambiguous>`, each emitting an
  artifact set + reconstructable audit trace + metrics under
  `orchestrator-service/docs/scenarios/<name>/`.
- **Docs** — this summary, the architecture doc (with the mapping table), and the two module READMEs.

## Validation approach (the testing pyramid actually used)

| Layer | Orchestrator | Shortener |
| ----- | ------------ | --------- |
| **Many fast unit tests** (pure logic, no Spring) | 83 tests: engine core with fake stages, fake `LlmClient`, injected `Sleeper`/`ApprovalProvider`; metrics/replan/staleness/policy/approval | pure: codegen, SSRF, validators, aliases |
| **Fewer integration tests** (Testcontainers, real infra) | `RedisStateStoreIT` (real Redis round-trip — caught a real serializer bug) | Postgres/Redis ITs: persistence, idempotency, cache degrade, analytics, rate limit, observability |
| **Targeted transport test** | `AnthropicLlmClientTest` (in-process HTTP mock: env-only key, no key/body in logs, 4xx not retried, 5xx retried) | — |

Tests are deterministic: no `Thread.sleep` races (backoff via injectable `Sleeper.noOp()`), no
wall-clock reliance (metrics tests use explicit `Instant`s). `mvn verify` gates both modules with
**Spotless + SpotBugs** on **JDK 21**.

## Risks, trade-offs & failure scenarios

- **LLM nondeterminism** — artifacts are *validated, not trusted*: each LLM stage's output must pass
  acceptance-criteria checks (exit-gate via retry) or routes to fallback/failure. Validators are
  keyword/structure heuristics, not semantic graders — deliberately conservative (can false-positive,
  which fails safe by blocking).
- **Crash mid-wave** loses that wave's in-flight work; state is persisted at **wave boundaries**, so a
  restart resumes from the last consistent snapshot. Durable per-stage journaling is the next step if
  needed.
- **Redis down at save** — the orchestrator treats its state store as the system of record for
  restart-survival, so it fails hard rather than silently losing history. (Contrast Part 1, where
  Redis is an *optional* cache and the shortener degrades to Postgres.)
- **Approval provider is selected at startup** (`ApprovalConfig`): a human TTY console gate, an
  audited auto-approval (`APPROVAL_MODE=auto`, recorded under the non-human approver id
  `non-interactive-auto-approver`), or a fail-fast that errors with guidance when stdin is
  non-interactive and auto is unset — never a silent safe-stop or a container dead-end. Whichever is
  chosen it is a single approval channel, so it is handled only on sequential waves; an approval gate
  inside a parallel wave is rejected as a misconfiguration (fail fast).
- **Artifact policy holds under parallelism.** The artifact guardrails are evaluated post-execution
  on each producing stage's own (per-stage namespaced) artifact, so the `testing ∥ documentation`
  wave can't let one branch's clean output shadow another's dangerous one; secret scanning still runs
  pre-execution over the full context.
- **Compensation that throws** is recorded (`COMPENSATION_FAILED`) and does not abort the rollback
  sweep — best-effort unwind, never a silent gap in the trail.
- **API key handling** — read from `ANTHROPIC_API_KEY` only, never stored as a value field, never
  logged, and the 4xx response body is never chained into exceptions (verified by test).
- **Actuator endpoints are unauthenticated** (accepted prototype boundary) — `/actuator/{health,info,
  prometheus}` with `management.endpoint.health.show-details: always` expose component health
  (DB/Redis) and the full metric set anonymously; the production fix is to restrict `/actuator/**` to
  an internal network/role and set `show-details: when-authorized`.

## Why not Kafka (the threshold)

A single Postgres + Redis + in-app async is right at this scale. The orchestrator drives **one
workflow per CLI run**; the shortener buffers clicks in a bounded in-app queue. Introduce a durable
log (Kafka) only when going **multi-instance** makes per-node buffering lossy on crash and counter
contention real, or when throughput outgrows synchronous DB writes. The change is contained to the
`ClickEventSink` seam (shortener) and would replace the orchestrator's per-wave persistence with an
event journal — neither is justified now, so neither is built.

## Assumptions

- Build/run on **JDK 21**; Docker is available for the Testcontainers ITs; `ANTHROPIC_API_KEY` is set
  for live scenario runs (automated tests use a fake `LlmClient`, no network).
- Re-planning's change-detection operates on the **workflow context** (the engine's source of truth);
  mapping an external artifact edit (a file on disk) into a changed context value is the caller's
  integration responsibility.

## Limitations — what this is *not*

This is **governed orchestration over a constrained scope**, not a general autonomous software
engineer. Concretely:

- It coordinates a **fixed SDLC DAG** over the shortener; it does not freely plan arbitrary tasks,
  invent new stages at runtime, or modify the product's source autonomously.
- LLM stages produce **SDLC artifacts** (test reports, docs, design/requirements reasoning), not
  shipped product code — the orchestrator *coordinates* delivery, it does not regenerate the product.
- The human owns **final approval and quality**; agents execute under bounded autonomy.

### Escape-hatch scoping (stated plainly)

- **P2.8 dynamic re-planning** — change-detection, staleness-marking, and automatic re-execution of
  the stale subset are all **implemented and tested**. Detection works on the workflow context; an
  external artifact watcher (filesystem hashing that derives the changed set from disk) is the one
  piece intentionally left at the integration boundary.
- **Live LLM end-to-end** (`./run <scenario>`, `run-sdlc`) requires a real API key and is a manual
  invocation; the automated suite proves wiring, governance, and validators with a deterministic fake.
- **Metrics → Micrometer/actuator** export is not wired; metrics are derived from the audit log on
  demand (single source of truth). A one-shot log→meter export is the documented next step.
