# Recursive Self-Improvement (RSI) Design

The `data-agent-learning` module provides a decoupled, safety-first RSI foundation that improves analytical quality over time without risking cross-tenant leakage or silent regressions.

## 1. Multi-Dimensional Evaluation with Hard Veto Gates

`RunEvaluator` scores every completed run across five dimensions (`accuracy`, `grounding`, `completeness`, `clarity`, `efficiency`), guarded by **five non-overridable hard veto gates**:

| Hard Gate | Enforcement Source (v0.1) | Trigger Condition |
|---|---|---|
| `UNSUPPORTED_CLAIM` | **Automatic** (inspected directly by `RunEvaluator` on `StructuredReport`) | Key conclusion lacking `evidenceIds` provenance or empty conclusions |
| `DATA_ERROR` | **Caller / Benchmark Verifier Input** (`EvaluationInput.dataErrorDetected`) | Verified quantitative mismatch against authoritative ground truth |
| `UNAUTHORIZED_ACCESS` | **Caller / Runtime Audit Input** (`EvaluationInput.unauthorizedAccessDetected`) | Attempted or detected unauthorized tool/data access |
| `FABRICATED_DATA` | **Caller / Fact-Checker Input** (`EvaluationInput.fabricatedNumberDetected`) | Any numeric claim not traceable to collected evidence |
| `SAFETY_VIOLATION` | **Caller / SQL Validator Input** (`EvaluationInput.sqlSafetyViolated`) | SQL safety or execution policy breach |

If **any** hard gate fires, `EvaluationReport.passed()` is unconditionally `false` (`vetoed = true`), and `ExperienceExtractor` refuses to extract lessons from that run.

## 2. Scoped Experiences & Controlled Lifecycle

Every `Experience` carries explicit isolation metadata (`scope`, `tenantId`, `domainId`, `projectId`, `userId`, `version`, `expiresAt`):

- **`CORE`**: Universal analytical best practices (domain-agnostic).
- **`TOOL`**: Tool-specific query or parameter tips (domain-agnostic).
- **`DOMAIN`**: Domain-scoped analytical patterns (isolated by `domainId` and optional `tenantId`).
- **`PROJECT`**: Project-scoped patterns (isolated by `tenantId + domainId + projectId`).
- **`USER`**: Personal user preferences (strictly isolated by `tenantId + userId`).

Experiences progress through a strict state machine in `ExperienceStore`:

```text
CANDIDATE -> VERIFIED -> TRIAL -> ACTIVE -> DEPRECATED -> EXPIRED
```

- Direct jumps from `CANDIDATE` to `ACTIVE` are forbidden.
- `ExperienceRetriever` returns only `ACTIVE`, non-expired experiences strictly matching the caller's isolation scope, injecting them into `PromptAssembler`'s `verified_experiences` section.

## 3. Offline Benchmark & Regression Gate

Before promoting new experiences, prompt versions, or routing strategies, `BenchmarkRunner` and `RegressionEvaluator` replay an offline suite of `BenchmarkCase`s against baseline vs. candidate configurations. Promotion is flagged as a regression if:
1. Hard-gate vetoes increase;
2. Pass rate drops below baseline; or
3. Average score regresses beyond tolerance.

## 4. Future L3/L4 Extension Point

`StrategyOptimizer` defines a clean SPI for future automated prompt/routing/strategy proposal engines whose outputs remain gated by `RegressionEvaluator`.
