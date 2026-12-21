# Architecture & Runtime Design

## 1. Layered Dependency Direction

All module dependencies are strictly acyclic and point inward toward `data-agent-spi`:

```text
data-agent-examples
   ├── data-agent-plugins  ──> data-agent-runtime ──> data-agent-core ──> data-agent-spi (pure JDK 17)
   ├── data-agent-learning ─────────────────────────> data-agent-core ──> data-agent-spi
   └── data-agent-semantic ─────────────────────────────────────────────> data-agent-spi
```

(`data-agent-runtime` and `data-agent-learning` are independent peers; applications wire experience retrieval into `AgentRuntime` via `experienceSupplier` without coupling runtime storage to RSI internals.)

- **Framework-agnostic**: Core and runtime modules have zero dependency on Spring, Servlet containers, or proprietary RPC frameworks.
- **Domain-agnostic**: `data-agent-spi`, `data-agent-core`, and `data-agent-runtime` contain zero industry-specific tables, metrics, or prompts.

## 2. Durable 8-State Machine

`RunStateMachine` enforces strict transitions:

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING
    QUEUED --> CANCELLED
    QUEUED --> FAILED
    RUNNING --> WAITING_TOOL
    WAITING_TOOL --> RUNNING
    RUNNING --> WAITING_USER
    WAITING_USER --> QUEUED
    RUNNING --> COMPLETED
    RUNNING --> PARTIAL
    RUNNING --> FAILED
    RUNNING --> CANCELLED
    WAITING_TOOL --> CANCELLED
    WAITING_USER --> CANCELLED
```

Terminal states (`COMPLETED`, `PARTIAL`, `FAILED`, `CANCELLED`) reject any further transition.

## 3. Idempotency, Leases, and Crash Recovery

- **Idempotency with Fingerprint Verification**: `RunRepository.createIdempotent` keys on `(tenant_id, owner_id, client_request_id)` and validates `request_fingerprint` (SHA-256 of domain, mode, goal, and parent run). Replaying the same request returns the existing run; reusing a `clientRequestId` with altered parameters throws `IdempotencyConflictException`.
- **Post-Commit Side Effects**: Events are published to `EventPublisher` and runs are triggered on `SchedulerProvider` strictly *after* the repository transaction commits.
- **Optimistic Leases & Renewal**: Workers acquire runs via conditional `(version, lease_owner, lease_until)` updates and renew leases periodically via `LeaseManager`. Stale writes fail with `OptimisticLeaseLostException`.
- **Safe Crash Recovery (`RunRecoveryService`)**:
  - Async remote steps left in `SUBMITTING` when a worker crashes are transitioned to `UNKNOWN` (`REMOTE_SUBMIT_UNKNOWN`) and are **never blindly resubmitted**.
  - Read-only synchronous steps in `PENDING_LOCAL` are marked safely retryable.
  - Remote cancellations are persisted as `RemoteCancelTicket` records and retried until confirmed.

## 4. Parallel Overlap Execution (`runAlongsideAsyncTool`)

When a planner submits a slow asynchronous analytical query (`WAITING_TOOL`), it may attach an independent read-only synchronous tool via `parallelSync`. Once the async ticket is durably committed, `AutonomousExplorer.runAlongsideAsyncTool` executes the synchronous tool while preserving the pending async ticket state intact.

## 5. Key Production Pitfalls Addressed

| Area | Pitfall Avoided | DataAnaAgent v0.1 Design |
|---|---|---|
| Scheduling | Single-threaded scheduler starvation across concurrent runs | `RunScheduler` uses a configurable multi-threaded worker pool (`>= 2` threads) + dedicated poller with double-checked `pendingRetrigger` |
| Event Streaming | Double multi-table polling per tick (500ms) & lost events during subscribe race | `EventStreamService` pre-registers with `ready=false`, heals sequence gaps, and executes ONE `pollSnapshot` + ONE `authCheck` per tick |
| Usage Monitoring | Unbounded async executor queue & full-table raw scans | `UsageMonitor` uses a bounded `ArrayBlockingQueue` with drop telemetry and O(buckets) incremental aggregation |
| JDBC Storage | Non-pooled `DriverManagerDataSource` & schema divergence missing model-call unique key | `JdbcRunRepository` accepts pooled `DataSource` (HikariCP factory provided; v0.1 pins `3.4.5` for offline compatibility, upgradeable to `5.x` online) and provides dialect-specific canonical DDLs (`schema.sql` for H2/ANSI, `schema-mysql.sql`, `schema-postgresql.sql`), all enforcing `uk_model_call_key` |
| Model Governance | Unbounded retries & mid-stream fallback corruption | `ModelRouter` hard-caps attempts at 2 (`correctOnce` at 1), enforces `VERIFY` model exclusion, and forbids fallback after first streamed chunk |
