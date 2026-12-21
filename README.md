# DataAnaAgent

**DataAnaAgent** is a domain-agnostic, framework-agnostic, model-agnostic, and storage-agnostic autonomous data analysis agent framework written in Java 17.

It separates analytical intelligence, durable execution, safety/governance, declarative business semantics, and recursive self-improvement (RSI) into clean, composable Maven modules with **zero Spring dependency** in the core and runtime layers.

## Spring Boot service

Use JDK 17 and Maven 3.9 from the repository root.

```bash
mvn verify
./scripts/run-boot.sh
```

Open [the Chinese analysis workspace](http://127.0.0.1:8080/). To keep runs, sessions and RSI candidates across restarts, launch with `./scripts/run-boot.sh --spring.profiles.active=file`. The launcher prints a temporary password for `demo` on loopback. The default demo uses synthetic CSVs, H2 and mock models. Run `python3 scripts/smoke-boot.py` after packaging for an isolated end-to-end test. See [service configuration and deployment](docs/spring-boot.md).

## Key Capabilities

- **Zero-Domain-Hardcoding Core**: Plug in any business domain via declarative `domain.yaml` + `semantic.yaml` + optional Markdown prompts and CSV/SQL datasets.
- **Controlled Autonomous Exploration**: Complexity-aware dynamic model tiering, iterative plan/replan, parallel overlap execution (`runAlongsideAsyncTool`) for synchronous tools while async queries run remotely, and cooperative cancellation.
- **SQL Safety & Query Template Reuse**: Whitelist-driven `SqlSafetyValidator` (read-only `SELECT`/`WITH`, single statement, forbidden keyword filter, tenant & date-span guards, auto `LIMIT`), single-pass `SQL_REPAIR`, and `QueryTemplate` typed literal reuse.
- **Cross-Model Review & Grounded Reporting**: Independent `ResultReviewer` (`VERIFY` strictly excludes the original planning model) and conclusion-first `StructuredReport` with evidence provenance, attribution insights, assumptions, and chart specs.
- **Durable 8-State Runtime**: Optimistic locking (`version`), lease acquisition & heartbeat renewal, idempotent creation with request fingerprint conflict checks, crash recovery (`SUBMITTING` async steps marked `UNKNOWN`, never blindly resubmitted), multi-threaded `RunScheduler`, isolated `(tenantId, ownerId, sessionId)` memory, and gap-healing `EventStreamService`.
- **Decoupled RSI Learning Layer**: Multi-dimensional `RunEvaluator` with non-overridable hard veto gates, scope-isolated `Experience` lifecycle (`CANDIDATE -> VERIFIED -> TRIAL -> ACTIVE -> DEPRECATED/EXPIRED`), and offline `BenchmarkRunner` / `RegressionEvaluator`.

## Architecture Overview

```mermaid
flowchart TD
    User[Application / CLI / API] --> Examples[data-agent-examples\nE-Commerce & SaaS Cross-Domain Demos]
    Boot[Spring Boot MVC / Security / Actuator] --> Runtime
    Boot --> Examples
    Examples --> Runtime[data-agent-runtime\n8-State FSM · Leases · Recovery · Session · EventStream]
    Examples --> Learning[data-agent-learning\nRunEvaluator · Hard Gates · Scoped Experiences · Benchmarks]
    Examples --> Semantic[data-agent-semantic\nYAML/JSON Semantic & Domain Loader]
    Examples --> Plugins[data-agent-plugins\nMemory/JDBC Storage · JDBC/CSV/MCP Tools · OpenAI/Mock Models]
    Plugins --> Runtime
    Runtime --> Core[data-agent-core\nExplorer · PromptAssembler · SqlSafety · Evidence · ModelRouter]
    Learning --> Core
    Core --> SPI[data-agent-spi\nZero-Dependency Interfaces & Records]
    Semantic --> SPI
```

## Module Structure

| Module | Dependencies | Responsibility |
|---|---|---|
| `data-agent-spi` | Pure JDK 17 (zero runtime deps) | Domain, tool, model, storage, security, event, scheduler, and control SPIs |
| `data-agent-core` | `spi`, Jackson, SLF4J | `PromptAssembler`, `AutonomousExplorer`, `SqlSafetyValidator`, `QueryTemplate`, `EvidenceInsights`, `ResultReviewer`, `StructuredReportBuilder`, `ModelRouter`, `BudgetLedger`, `UsageMonitor` |
| `data-agent-runtime` | `spi`, `core` | 8-state `RunStateMachine`, `AgentRuntime`, `LeaseManager`, `RunRecoveryService`, multi-threaded `RunScheduler`, `ConversationManager`, `EventStreamService` |
| `data-agent-semantic` | `spi`, Jackson YAML | `YamlSemanticLoader`, `SemanticValidator`, `DeclarativeDomainProvider` |
| `data-agent-learning` | `spi`, `core` | `RunEvaluator` (hard veto gates), `RunReflector`, `ExperienceStore`, `ExperienceExtractor`, `ExperienceRetriever`, `BenchmarkRunner`, `RegressionEvaluator`, `StrategyOptimizer` |
| `data-agent-plugins` | `spi`, `core`, `runtime`, HikariCP, H2 | `InMemoryRunRepository`, `JdbcRunRepository` + canonical `schema.sql`, `JdbcReadOnlySqlTool`, `AsyncSqlTool`, `CsvH2TableLoader`, `McpToolAdapter`, `OpenAiCompatibleModelProvider`, `MockModelProvider` |
| `data-agent-examples` | All modules | Reference `ecommerce` and `saas` domains, synthetic CSVs, and `DataAgentQuickStartMain` |
| `data-agent-app` | Examples and Spring Boot | HTTP, authentication, JDBC migrations, composition and lifecycle |

## QuickStart (Zero API Key, Zero External Database)

### 1. Build and Run Full Test Suite

```bash
mvn test
# Or offline if dependencies are cached locally:
mvn -o test
```

### 2. Run the Offline Cross-Domain Demo

Loads synthetic `ecommerce` (`orders`, `users`, `products`, `payments`) and `saas` (`subscriptions`, `events`) CSV datasets into embedded H2, runs autonomous analysis + RSI evaluation on E-Commerce, then switches to SaaS on the exact same `AgentRuntime` instance:

```bash
mvn -o test-compile
./scripts/run-quickstart.sh
```

The parent imports the Spring Boot BOM for shared versions, including Jackson, HikariCP and H2. The CLI uses the same versions.

### 3. Connecting a Real OpenAI-Compatible Model

No endpoints or credentials are ever hardcoded. Set environment variables and wire `OpenAiCompatibleModelProvider`:

```bash
export DATA_AGENT_API_BASE_URL="https://api.openai.com/v1"
export DATA_AGENT_API_KEY="your-api-key"
```

```java
ModelProvider liveProvider = new OpenAiCompatibleModelProvider(
    OpenAiCompatibleModelProvider.Config.fromEnvironment()
);
```

## Documentation

- [Architecture & Runtime Design](docs/architecture.md)
- [Plugin Development Guide](docs/plugin-development.md)
- [Domain & Semantic Onboarding Guide](docs/domain-development.md)
- [Recursive Self-Improvement (RSI) Design](docs/rsi-design.md)
- [Decoupling & Architectural Refactoring Notes](docs/decoupling-mapping.md)
