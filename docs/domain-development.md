# Domain & Semantic Onboarding Guide

Onboarding a new business domain into DataAnaAgent requires **zero changes** to `data-agent-core` or `data-agent-runtime`.

## 1. Directory Layout

Create a domain folder following the pattern in `examples/ecommerce/` or `examples/saas/`:

```text
my-domain/
├── domain.yaml          # Domain metadata, timezone, and knowledge articles
├── semantic.yaml        # Whitelisted datasets, metrics, dimensions, relationships, strategies
├── prompts/
│   └── domain-rules.md  # Domain-specific analytical caveats and conventions
└── data/                # Optional CSV files for zero-database local testing
    └── facts.csv
```

## 2. `domain.yaml` Specification

```yaml
id: finance
displayName: Corporate Finance Analytics
description: Ledger revenue, cost centers, and budget variance.
timezone: UTC
knowledge:
  - id: fin-ebitda
    title: EBITDA Accounting Policy
    category: metrics
    content: Exclude one-time restructuring charges when reporting adjusted EBITDA.
    tags: [ebitda, margin]
```

## 3. `semantic.yaml` Specification

Declare all queryable datasets, safety limits, metrics, dimensions, and decomposition relationships:

- **`datasets`**: Only tables declared here are accepted by `SqlSafetyValidator`. Set `requireDateFilter: true`, `dateColumn`, `dateFormat` (`yyyy-MM-dd` or `yyyyMMdd`), `maxScanDays`, and optional `tenantColumn`.
- **`metrics`**: Provide `id`, `name`, `datasetId`, SQL `expression`, `unit`, `additive`, and `aliases`.
- **`dimensions`**: Groupable/filterable columns mapped to datasets.
- **`metric_relationships`**: `MULTIPLICATIVE`, `ADDITIVE`, `RATIO`, or `DRILLDOWN` trees linking parent metrics to child metrics and drilldown dimensions.
- **`strategies`**: Reusable playbooks with trigger keywords and recommended investigation steps.

`YamlSemanticLoader.loadFromDirectory(path)` runs `SemanticValidator` automatically at load time to catch broken dataset, metric, or dimension references early.

## 4. Registering the Domain

```java
SemanticModel model = YamlSemanticLoader.loadFromDirectory(Path.of("my-domain"));
DomainProvider provider = new DeclarativeDomainProvider(model);
runtime.registerDomain(provider);
```

Because `ConversationManager` is domain-aware, switching a user session from one domain to another automatically clears stale filters and evidence references from the previous domain.
