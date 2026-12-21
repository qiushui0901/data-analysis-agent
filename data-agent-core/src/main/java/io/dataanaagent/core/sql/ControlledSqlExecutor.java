package io.dataanaagent.core.sql;

import io.dataanaagent.core.model.ModelCallContext;
import io.dataanaagent.core.model.ModelRouter;
import io.dataanaagent.core.prompt.PromptAssembler;
import io.dataanaagent.spi.model.DataClass;
import io.dataanaagent.spi.model.ModelRequest;
import io.dataanaagent.spi.model.ModelResponse;
import io.dataanaagent.spi.model.ModelTaskType;
import io.dataanaagent.spi.tool.AgentTool;
import io.dataanaagent.spi.tool.ExecutionContext;
import io.dataanaagent.spi.tool.ToolRequest;
import io.dataanaagent.spi.tool.ToolResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Executes SQL through {@link SqlSafetyValidator} and an {@link AgentTool},
 * invoking at most ONE {@link ModelTaskType#SQL_REPAIR} pass on validation or execution failure.
 */
public final class ControlledSqlExecutor {

    public record SqlExecutionOutcome(
            ToolResult toolResult,
            String executedSql,
            boolean repaired,
            List<String> validationWarnings
    ) {}

    private final SqlSafetyValidator validator;
    private final ModelRouter modelRouter;
    private final PromptAssembler promptAssembler;

    public ControlledSqlExecutor(SqlSafetyValidator validator, ModelRouter modelRouter, PromptAssembler promptAssembler) {
        this.validator = validator == null ? new SqlSafetyValidator() : validator;
        this.modelRouter = modelRouter;
        this.promptAssembler = promptAssembler == null ? new PromptAssembler() : promptAssembler;
    }

    public SqlExecutionOutcome execute(ExecutionContext execCtx,
                                       AgentTool sqlTool,
                                       String purpose,
                                       String candidateSql,
                                       ModelCallContext repairCallCtx) {
        Objects.requireNonNull(execCtx, "execCtx");
        Objects.requireNonNull(sqlTool, "sqlTool");
        execCtx.cancellationToken().throwIfCancelled();

        SqlSafetyValidator.ValidationResult check = validator.validate(execCtx.domainContext(), execCtx.tenantId(), candidateSql);
        if (!check.ok()) {
            if (modelRouter == null || repairCallCtx == null) {
                return new SqlExecutionOutcome(
                        ToolResult.failed("SQL_VALIDATION_FAILED", String.join("; ", check.errors())),
                        candidateSql, false, List.of());
            }
            String repairedSql = repairSql(execCtx, candidateSql, "Validation failed: " + String.join("; ", check.errors()), repairCallCtx);
            if (repairedSql == null || repairedSql.isBlank()) {
                return new SqlExecutionOutcome(
                        ToolResult.failed("SQL_REPAIR_FAILED", String.join("; ", check.errors())),
                        candidateSql, true, List.of());
            }
            SqlSafetyValidator.ValidationResult recheck = validator.validate(execCtx.domainContext(), execCtx.tenantId(), repairedSql);
            if (!recheck.ok()) {
                return new SqlExecutionOutcome(
                        ToolResult.failed("SQL_VALIDATION_FAILED", String.join("; ", recheck.errors())),
                        repairedSql, true, List.of());
            }
            ToolResult result = runTool(execCtx, sqlTool, purpose, recheck.normalizedSql());
            return new SqlExecutionOutcome(result, recheck.normalizedSql(), true, recheck.warnings());
        }

        ToolResult initial = runTool(execCtx, sqlTool, purpose, check.normalizedSql());
        if (initial.status() == ToolResult.Status.FAILED && modelRouter != null && repairCallCtx != null) {
            String repairedSql = repairSql(execCtx, check.normalizedSql(),
                    "Execution failed (" + initial.errorCode() + "): " + initial.errorMessage(), repairCallCtx);
            if (repairedSql != null && !repairedSql.isBlank()) {
                SqlSafetyValidator.ValidationResult recheck = validator.validate(execCtx.domainContext(), execCtx.tenantId(), repairedSql);
                if (recheck.ok()) {
                    ToolResult retryResult = runTool(execCtx, sqlTool, purpose, recheck.normalizedSql());
                    return new SqlExecutionOutcome(retryResult, recheck.normalizedSql(), true, recheck.warnings());
                }
            }
        }
        return new SqlExecutionOutcome(initial, check.normalizedSql(), false, check.warnings());
    }

    private ToolResult runTool(ExecutionContext ctx, AgentTool sqlTool, String purpose, String normalizedSql) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("sql", normalizedSql);
        args.put("purpose", purpose == null ? "sql_query" : purpose);
        return sqlTool.execute(ctx, new ToolRequest(sqlTool.definition().name(), purpose, args));
    }

    private String repairSql(ExecutionContext execCtx, String brokenSql, String errorDetail, ModelCallContext repairCtx) {
        execCtx.cancellationToken().throwIfCancelled();
        Map<String, Object> runtimeCtx = new LinkedHashMap<>();
        runtimeCtx.put("brokenSql", brokenSql);
        runtimeCtx.put("error", errorDetail);
        PromptAssembler.AssembledPrompt assembled = promptAssembler.assemble(new PromptAssembler.AssemblyRequest(
                "sql-repair.md",
                List.of(),
                false,
                execCtx.domainContext(),
                runtimeCtx,
                List.of(),
                "Repair this read-only SQL query and return only the corrected SQL."
        ));
        ModelRequest req = new ModelRequest(
                ModelTaskType.SQL_REPAIR,
                assembled.systemPrompt(),
                assembled.userPrompt(),
                2048,
                DataClass.AGGREGATE,
                null,
                30_000
        );
        try {
            ModelResponse resp = modelRouter.correctOnce(ModelTaskType.SQL_REPAIR, repairCtx, req);
            return extractSql(resp.text());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public static String extractSql(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            trimmed = trimmed.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "").trim();
        }
        return trimmed;
    }
}
