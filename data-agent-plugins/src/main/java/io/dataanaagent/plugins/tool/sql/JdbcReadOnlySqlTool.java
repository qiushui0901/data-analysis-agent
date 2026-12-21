package io.dataanaagent.plugins.tool.sql;

import io.dataanaagent.core.sql.SqlSafetyValidator;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.TabularData;
import io.dataanaagent.spi.tool.ToolDefinition;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Generic read-only JDBC SQL execution tool supporting H2, MySQL, PostgreSQL, or DuckDB.
 * Enforces {@link SqlSafetyValidator}, query timeouts, and strict row caps.
 */
public final class JdbcReadOnlySqlTool implements AgentTool {

    private final String toolName;
    private final String engineLabel;
    private final DataSource dataSource;
    private final SqlSafetyValidator validator;
    private final int maxRows;
    private final int queryTimeoutSeconds;

    public JdbcReadOnlySqlTool(String toolName,
                               String engineLabel,
                               DataSource dataSource,
                               SqlSafetyValidator validator,
                               int maxRows,
                               int queryTimeoutSeconds) {
        this.toolName = toolName == null ? "sql.query" : toolName;
        this.engineLabel = engineLabel == null ? "jdbc" : engineLabel;
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.validator = validator == null ? new SqlSafetyValidator() : validator;
        this.maxRows = Math.max(1, maxRows);
        this.queryTimeoutSeconds = Math.max(1, queryTimeoutSeconds);
    }

    public JdbcReadOnlySqlTool(DataSource dataSource) {
        this("sql.query", "jdbc", dataSource, new SqlSafetyValidator(), SqlSafetyValidator.DEFAULT_MAX_ROWS, 30);
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(
                toolName,
                "Execute a validated read-only SQL query against whitelisted domain datasets (" + engineLabel + ").",
                Map.of("sql", "string (required)", "purpose", "string (optional)"),
                Map.of("columns", "string[]", "rows", "any[][]"),
                true,
                false,
                List.of("tool:" + toolName)
        );
    }

    @Override
    public ToolResult execute(ExecutionContext context, ToolRequest request) {
        context.cancellationToken().throwIfCancelled();
        String rawSql = request.stringArg("sql");
        SqlSafetyValidator.ValidationResult check = validator.validate(context.domainContext(), context.tenantId(), rawSql);
        if (!check.ok()) {
            return ToolResult.failed("SQL_VALIDATION_FAILED", String.join("; ", check.errors()));
        }
        String normalizedSql = check.normalizedSql();
        try (Connection conn = dataSource.getConnection()) {
            boolean prevReadOnly = conn.isReadOnly();
            conn.setReadOnly(true);
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(queryTimeoutSeconds);
                stmt.setMaxRows(maxRows + 1);
                try (ResultSet rs = stmt.executeQuery(normalizedSql)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    List<String> columns = new ArrayList<>(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        columns.add(meta.getColumnLabel(i).toLowerCase());
                    }
                    List<List<Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        context.cancellationToken().throwIfCancelled();
                        if (rows.size() >= maxRows) {
                            truncated = true;
                            break;
                        }
                        List<Object> row = new ArrayList<>(colCount);
                        for (int i = 1; i <= colCount; i++) {
                            row.add(rs.getObject(i));
                        }
                        rows.add(row);
                    }
                    TabularData table = new TabularData(columns, rows, normalizedSql, engineLabel, "", truncated, Map.of());
                    String title = request.purpose() != null && !request.purpose().isBlank() ? request.purpose() : toolName;
                    return rows.isEmpty() ? ToolResult.empty(title, table) : ToolResult.ready(title, table);
                }
            } finally {
                try {
                    conn.setReadOnly(prevReadOnly);
                } catch (SQLException ignored) {
                    // best-effort connection pool hygiene
                }
            }
        } catch (SQLException ex) {
            return ToolResult.failed("SQL_EXECUTION_ERROR", ex.getMessage());
        }
    }
}
