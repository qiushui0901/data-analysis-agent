package io.dataanaagent.examples;

import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.plugins.tool.sql.JdbcReadOnlySqlTool;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-domain read-only SQL tool delegating execution to the {@link DataSource}
 * registered for the active {@link ExecutionContext#domainId()}.
 */
public final class DomainRoutedSqlTool implements AgentTool {

    private final Map<String, JdbcReadOnlySqlTool> delegates = new ConcurrentHashMap<>();
    private final SqlSafetyValidator validator;

    public DomainRoutedSqlTool(SqlSafetyValidator validator) {
        this.validator = validator == null ? new SqlSafetyValidator() : validator;
    }

    public DomainRoutedSqlTool registerDomainDataSource(String domainId, DataSource dataSource) {
        return registerDomainDataSource(domainId, "h2", dataSource, 500, 15);
    }

    public DomainRoutedSqlTool registerDomainDataSource(String domainId, String engineLabel, DataSource dataSource,
                                                        int maxRows, int queryTimeoutSeconds) {
        delegates.put(domainId, new JdbcReadOnlySqlTool("sql.query", engineLabel, dataSource, validator, maxRows, queryTimeoutSeconds));
        return this;
    }

    public void unregisterDomainDataSource(String domainId) {
        if (domainId != null) {
            delegates.remove(domainId);
        }
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                "sql.query",
                "Execute a validated read-only SQL query against the active domain's whitelisted datasets.",
                Map.of("sql", "string", "purpose", "string"),
                Map.of("columns", "string[]", "rows", "any[][]"),
                true,
                false,
                List.of("tool:sql.query")
        );
    }

    @Override
    public ToolResult execute(ExecutionContext context, ToolRequest request) {
        JdbcReadOnlySqlTool delegate = delegates.get(context.domainId());
        if (delegate == null) {
            return ToolResult.failed("DOMAIN_DATASOURCE_MISSING", "No datasource registered for domain " + context.domainId());
        }
        return delegate.execute(context, request);
    }
}
