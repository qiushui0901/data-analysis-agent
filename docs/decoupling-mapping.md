# Decoupling & Architectural Refactoring Notes

This document summarizes how DataAnaAgent v0.1 extracts and generalizes autonomous data analysis patterns from a monolithic business-coupled backend into a clean, domain-agnostic open-source framework. All descriptions below are intentionally generic and decoupled from any proprietary business domain or internal infrastructure.

## 1. Capability Mapping (Monolith -> Open-Source Framework)

| Generic Source Responsibility | DataAnaAgent Module & Component | Key Decoupling & Generalization |
|---|---|---|
| Hardcoded domain metrics, dictionaries & business knowledge services | `data-agent-spi` (`DomainProvider`, `DomainContext`) + `data-agent-semantic` (`YamlSemanticLoader`, `DeclarativeDomainProvider`) | Replaced hardcoded industry tables/metrics with declarative YAML/JSON schemas, metric trees, and load-time validation |
| Business-specific autonomous exploration loop & parallel query overlap | `data-agent-core` (`AutonomousExplorer`, `ExplorationPlanner`, `ExplorationState`) | Generalized engine-specific async/sync overlap into `runAlongsideAsyncTool`; removed all industry keywords from core planner |
| Engine-specific SQL safety checks & session query shape reuse | `data-agent-core` (`SqlSafetyValidator`, `ControlledSqlExecutor`, `QueryTemplate`) | Replaced static table whitelists and domain-specific predicates with `DatasetDefinition`-driven whitelist validation and generic typed literal templates |
| Pre-execution cross-model audit, insights, reuse & dynamic report builder | `data-agent-core` (`ResultReviewer`, `EvidenceInsights`, `EvidenceReusePolicy`, `StructuredReportBuilder`) | Generalized numeric attribution decomposition, freshness/scope/auth evidence reuse, and conclusion-first report contracts |
| Model routing, budget ledger & usage telemetry | `data-agent-core` (`ModelRouter`, `ModelRegistry`, `RoutingPolicy`, `BudgetLedger`, `UsageMonitor`) | Removed Spring/gateway coupling; added bounded async write queue and O(buckets) incremental aggregation |
| Durable run DAO, lease scheduler, session memory & SSE stream | `data-agent-runtime` (`RunStateMachine`, `AgentRuntime`, `LeaseManager`, `RunRecoveryService`, `RunScheduler`, `ConversationManager`, `EventStreamService`) | Separated runtime orchestration from persistence via `RunRepository` / `SessionStore` SPIs; added strict tenant isolation |
| Storage, SQL, MCP & LLM gateway adapters | `data-agent-plugins` (`InMemoryRunRepository`, `JdbcRunRepository`, `JdbcReadOnlySqlTool`, `AsyncSqlTool`, `CsvH2TableLoader`, `McpToolAdapter`, `OpenAiCompatibleModelProvider`, `MockModelProvider`) | Zero-dependency memory mode + CSV-to-H2 quickstart; standard pooled JDBC; vendor-agnostic OpenAI-compatible HTTP & MCP SPIs |
| Ad-hoc offline benchmark scripts | `data-agent-learning` (`RunEvaluator`, `RunReflector`, `ExperienceStore`, `BenchmarkRunner`, `RegressionEvaluator`) | Elevated evaluation & experience reuse into a first-class, hard-gate-protected RSI layer |

## 2. Structural Pitfalls Fixed in v0.1

1. **Single-Threaded Scheduler Bottleneck**: Replaced single-threaded execution defaults with a configurable multi-threaded `RunScheduler` worker pool (`>= 2` threads) and lock-free `pendingRetrigger` double-checking.
2. **Duplicate Multi-Table Polling in Event Stream**: Consolidated run state and incremental event reads into a single `RunRepository.pollSnapshot` transaction per tick with a single authorization check.
3. **Unbounded Async Queue & Full-Table Usage Scans**: Replaced unbounded single-thread queue and full-table reads in usage telemetry with a bounded `ArrayBlockingQueue` (tracking dropped writes) and incremental daily/model/task buckets.
4. **JDBC Pooling & Schema Divergence**: Eliminated non-pooled `DriverManagerDataSource` usage in favor of external `DataSource` / HikariCP pooling, and unified DDL into a single canonical `schema.sql` containing `uk_model_call_key (run_id, decision_no, call_no, attempt)` and `uk_agent_run_tenant_owner_req`.
5. **Idempotency Silent Parameter Mismatch**: Added SHA-256 `request_fingerprint` verification on `clientRequestId` replay so conflicting parameters raise `IdempotencyConflictException` rather than silently returning an unrelated run.
