# Plugin Development Guide

DataAnaAgent achieves storage, model, tool, and security independence through `data-agent-spi`. Every plugin implements a small, pure-Java interface.

## 1. Implementing a `ModelProvider`

Implement `io.dataanaagent.spi.model.ModelProvider` and register it in `ModelRegistry` alongside its `ModelCapabilities`:

```java
public final class CustomModelProvider implements ModelProvider {
    @Override
    public String providerId() { return "custom-llm"; }

    @Override
    public ModelResponse complete(String modelId, ModelRequest request) {
        // Call your gateway/SDK, map HTTP 429/5xx to retryable ModelException,
        // map HTTP 401/403/400 to non-retryable ModelException.
    }
}
```

Security rules:
- Never hardcode URLs or API keys in code; inject via configuration or environment variables.
- Declare `allowedDataClasses` accurately in `ModelCapabilities` (`SYNTHETIC`, `AGGREGATE`, `REDACTED`, `RESTRICTED`).

## 2. Implementing an `AgentTool`

Implement `io.dataanaagent.spi.tool.AgentTool`:

- **Synchronous tools**: Return `ToolResult.ready(...)`, `ToolResult.empty(...)`, or `ToolResult.failed(...)` from `execute(...)`.
- **Asynchronous tools**: Set `async = true` in `ToolDefinition`, return `ToolResult.pending(title, remoteTicketId, suggestedPollMs, meta)` from `execute(...)`, and implement `poll(...)` and `cancel(...)`.
- Always check `context.cancellationToken().throwIfCancelled()` before heavy work.
- For SQL tools, always pass SQL through `SqlSafetyValidator` before execution and mark JDBC connections read-only.

## 3. Implementing a `RunRepository` or `SessionStore`

Implement `io.dataanaagent.spi.storage.RunRepository` to plug in PostgreSQL, MySQL, DynamoDB, or Redis-backed stores:
- Enforce unique `(tenant_id, owner_id, client_request_id)` with `request_fingerprint` verification.
- Enforce optimistic locking on `version` and `lease_owner`.
- Commit state updates and monotonically sequenced `EventRecord`s atomically.
- Deduplicate model call audits via `(run_id, decision_no, call_no, attempt)`.

## 4. Implementing an `AuthorizationProvider`

Implement `io.dataanaagent.spi.security.AuthorizationProvider` to integrate RBAC/ABAC:

```java
AuthorizationProvider rbac = (tenantId, ownerId, domainId, permission, scope) ->
    policyEngine.check(tenantId, ownerId, domainId, permission, scope);
```

`AgentRuntime`, `AutonomousExplorer`, `ConversationManager`, `EvidenceReusePolicy`, and `EventStreamService` invoke `AuthorizationProvider` continuously—including during async polling, evidence reuse, and live streaming—so revoked permissions take effect immediately.
