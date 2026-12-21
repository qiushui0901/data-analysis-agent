package io.dataanaagent.plugins.storage.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.dataanaagent.spi.storage.EventRecord;
import io.dataanaagent.spi.storage.ModelCallAuditRecord;
import io.dataanaagent.spi.storage.RemoteCancelTicket;
import io.dataanaagent.spi.storage.RunRecord;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.spi.storage.RunState;
import io.dataanaagent.spi.storage.StepRecord;
import io.dataanaagent.spi.storage.StepState;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Standard JDBC {@link RunRepository} backed by a pooled {@link DataSource} (e.g., HikariCP).
 * Fixes non-pooled DataSource and schema divergence issues by executing the canonical DDL
 * ({@code /schema/schema.sql} for H2/ANSI, plus MySQL/PostgreSQL variants in {@code /schema/})
 * and managing explicit JDBC transactions with injectable {@link Clock}.
 */
public final class JdbcRunRepository implements RunRepository {

    private final DataSource dataSource;
    private final Clock clock;

    public JdbcRunRepository(DataSource dataSource, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public JdbcRunRepository(DataSource dataSource) {
        this(dataSource, Clock.systemUTC());
    }

    public static HikariDataSource createPooledDataSource(String jdbcUrl, String username, String password, int maxPoolSize) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(jdbcUrl);
        cfg.setUsername(username);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(Math.max(2, maxPoolSize));
        cfg.setAutoCommit(true);
        return new HikariDataSource(cfg);
    }

    public void initializeSchema() {
        String ddl = loadCanonicalSchemaSql();
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            for (String statement : ddl.split(";")) {
                String trimmed = statement.replaceAll("(?m)^--.*$", "").trim();
                if (!trimmed.isEmpty()) {
                    stmt.execute(trimmed);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to initialize canonical JDBC schema", ex);
        }
    }

    public static String loadCanonicalSchemaSql() {
        try (InputStream is = JdbcRunRepository.class.getResourceAsStream("/schema/schema.sql")) {
            if (is == null) throw new IllegalStateException("Missing /schema/schema.sql resource");
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to read /schema/schema.sql", ex);
        }
    }

    @Override
    public CreateResult createIdempotent(RunRecord draft, List<EventDraft> initialEvents) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<RunRecord> existing = findByIdempotencyKey(conn, draft.tenantId(), draft.ownerId(), draft.clientRequestId());
                if (existing.isPresent()) {
                    conn.rollback();
                    RunRecord found = existing.get();
                    if (!found.requestFingerprint().equals(draft.requestFingerprint())) {
                        throw new IdempotencyConflictException(
                                "clientRequestId '" + draft.clientRequestId() + "' conflict with existing parameters");
                    }
                    return new CreateResult(found, false, List.of());
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO agent_run (run_id, tenant_id, owner_id, session_id, domain_id, mode, policy_version, "
                                + "client_request_id, request_fingerprint, parent_run_id, goal, state_json, budget_json, "
                                + "state, version, lease_owner, lease_until, next_run_at, deadline, cancel_requested, "
                                + "pending_question_id, result_json, created_at, updated_at) "
                                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    ps.setString(1, draft.runId());
                    ps.setString(2, draft.tenantId());
                    ps.setString(3, draft.ownerId());
                    ps.setString(4, draft.sessionId());
                    ps.setString(5, draft.domainId());
                    ps.setString(6, draft.mode());
                    ps.setString(7, draft.policyVersion());
                    ps.setString(8, draft.clientRequestId());
                    ps.setString(9, draft.requestFingerprint());
                    ps.setString(10, draft.parentRunId());
                    ps.setString(11, draft.goal());
                    ps.setString(12, draft.stateJson());
                    ps.setString(13, draft.budgetJson());
                    ps.setString(14, draft.state().name());
                    ps.setLong(15, draft.version());
                    ps.setString(16, draft.leaseOwner());
                    setTimestamp(ps, 17, draft.leaseUntil());
                    setTimestamp(ps, 18, draft.nextRunAt());
                    setTimestamp(ps, 19, draft.deadline());
                    ps.setBoolean(20, draft.cancelRequested());
                    ps.setString(21, draft.pendingQuestionId());
                    ps.setString(22, draft.resultJson());
                    setTimestamp(ps, 23, draft.createdAt());
                    setTimestamp(ps, 24, draft.updatedAt());
                    ps.executeUpdate();
                }

                List<EventRecord> committed = appendEvents(conn, draft.runId(), initialEvents, draft.createdAt());
                conn.commit();
                return new CreateResult(draft, true, committed);
            } catch (SQLException ex) {
                conn.rollback();
                // Handle concurrent unique constraint violation on uk_agent_run_tenant_owner_req
                if (ex.getSQLState() != null && ex.getSQLState().startsWith("23")) {
                    Optional<RunRecord> concurrent = findByIdempotencyKey(conn, draft.tenantId(), draft.ownerId(), draft.clientRequestId());
                    if (concurrent.isPresent()) {
                        RunRecord found = concurrent.get();
                        if (!found.requestFingerprint().equals(draft.requestFingerprint())) {
                            throw new IdempotencyConflictException(
                                    "clientRequestId '" + draft.clientRequestId() + "' conflict with existing parameters");
                        }
                        return new CreateResult(found, false, List.of());
                    }
                }
                throw new IllegalStateException("createIdempotent failed", ex);
            } catch (RuntimeException ex) {
                conn.rollback();
                if (ex instanceof IdempotencyConflictException ice) throw ice;
                throw ex;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("createIdempotent connection failed", ex);
        }
    }

    @Override
    public Optional<RunRecord> findRun(String runId) {
        try (Connection conn = dataSource.getConnection()) {
            return findRunById(conn, runId);
        } catch (SQLException ex) {
            throw new IllegalStateException("findRun failed", ex);
        }
    }

    @Override
    public Optional<RunRecord> claimLease(String runId, String leaseOwner, Instant now, Instant leaseUntil) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<RunRecord> opt = findRunById(conn, runId);
                if (opt.isEmpty()) {
                    conn.rollback();
                    return Optional.empty();
                }
                RunRecord r = opt.get();
                if (r.state().isTerminal() || r.state() == RunState.WAITING_USER) {
                    conn.rollback();
                    return Optional.empty();
                }
                RunState nextState = r.state() == RunState.QUEUED ? RunState.RUNNING : r.state();
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE agent_run SET state = ?, version = version + 1, lease_owner = ?, lease_until = ?, updated_at = ? "
                                + "WHERE run_id = ? AND version = ? "
                                + "AND ((lease_owner IS NULL AND (next_run_at IS NULL OR next_run_at <= ?)) "
                                + "OR (lease_owner IS NOT NULL AND lease_until <= ?))")) {
                    ps.setString(1, nextState.name());
                    ps.setString(2, leaseOwner);
                    setTimestamp(ps, 3, leaseUntil);
                    setTimestamp(ps, 4, now);
                    ps.setString(5, runId);
                    ps.setLong(6, r.version());
                    setTimestamp(ps, 7, now);
                    setTimestamp(ps, 8, now);
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        conn.rollback();
                        return Optional.empty();
                    }
                }
                Optional<RunRecord> claimed = findRunById(conn, runId);
                conn.commit();
                return claimed;
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("claimLease failed", ex);
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("claimLease connection failed", ex);
        }
    }

    @Override
    public boolean renewLease(String runId, String leaseOwner, long expectedVersion, Instant newLeaseUntil) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE agent_run SET lease_until = ?, updated_at = ? "
                             + "WHERE run_id = ? AND lease_owner = ? AND version = ?")) {
            setTimestamp(ps, 1, newLeaseUntil);
            setTimestamp(ps, 2, clock.instant());
            ps.setString(3, runId);
            ps.setString(4, leaseOwner);
            ps.setLong(5, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException ex) {
            return false;
        }
    }

    @Override
    public List<String> findDueOrExpiredRuns(Instant now, int limit) {
        List<String> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT run_id FROM agent_run WHERE state IN ('QUEUED','RUNNING','WAITING_TOOL') "
                             + "AND ((lease_owner IS NULL AND (next_run_at IS NULL OR next_run_at <= ?)) "
                             + "OR (lease_owner IS NOT NULL AND lease_until <= ?)) "
                             + "ORDER BY created_at ASC")) {
            setTimestamp(ps, 1, now);
            setTimestamp(ps, 2, now);
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("findDueOrExpiredRuns failed", ex);
        }
        return out;
    }

    @Override
    public CommitResult commitTransition(String runId, String leaseOwner, long expectedVersion,
                                         RunState nextState, String stateJson, String budgetJson,
                                         Instant nextRunAt, String pendingQuestionId, String resultJson,
                                         boolean releaseLease, List<EventDraft> drafts) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Instant now = clock.instant();
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE agent_run SET state = ?, state_json = ?, budget_json = ?, next_run_at = ?, "
                                + "pending_question_id = ?, result_json = ?, version = version + 1, "
                                + "lease_owner = ?, lease_until = ?, updated_at = ? "
                                + "WHERE run_id = ? AND lease_owner = ? AND version = ?")) {
                    ps.setString(1, nextState.name());
                    ps.setString(2, stateJson);
                    ps.setString(3, budgetJson);
                    setTimestamp(ps, 4, nextRunAt);
                    ps.setString(5, pendingQuestionId);
                    ps.setString(6, resultJson);
                    ps.setString(7, releaseLease ? null : leaseOwner);
                    setTimestamp(ps, 8, releaseLease ? null : now.plusSeconds(30));
                    setTimestamp(ps, 9, now);
                    ps.setString(10, runId);
                    ps.setString(11, leaseOwner);
                    ps.setLong(12, expectedVersion);
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        throw new OptimisticLeaseLostException("Optimistic lease lost for run " + runId);
                    }
                }
                List<EventRecord> committed = appendEvents(conn, runId, drafts, now);
                RunRecord updated = findRunById(conn, runId).orElseThrow();
                conn.commit();
                return new CommitResult(updated, committed);
            } catch (RuntimeException | SQLException ex) {
                conn.rollback();
                if (ex instanceof OptimisticLeaseLostException o) throw o;
                throw new IllegalStateException("commitTransition failed", ex);
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("commitTransition connection failed", ex);
        }
    }

    @Override
    public CommitResult answerClarification(String runId, String expectedQuestionId, String nextStateJson,
                                            Instant nextRunAt, List<EventDraft> drafts) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Instant now = clock.instant();
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE agent_run SET state = 'QUEUED', state_json = ?, next_run_at = ?, "
                                + "pending_question_id = NULL, version = version + 1, updated_at = ? "
                                + "WHERE run_id = ? AND state = 'WAITING_USER' AND pending_question_id = ?")) {
                    ps.setString(1, nextStateJson);
                    setTimestamp(ps, 2, nextRunAt);
                    setTimestamp(ps, 3, now);
                    ps.setString(4, runId);
                    ps.setString(5, expectedQuestionId);
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        throw new IllegalArgumentException("Clarification state or questionId mismatch");
                    }
                }
                List<EventRecord> committed = appendEvents(conn, runId, drafts, now);
                RunRecord updated = findRunById(conn, runId).orElseThrow();
                conn.commit();
                return new CommitResult(updated, committed);
            } catch (RuntimeException | SQLException ex) {
                conn.rollback();
                if (ex instanceof IllegalArgumentException iae) throw iae;
                throw new IllegalStateException("answerClarification failed", ex);
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("answerClarification connection failed", ex);
        }
    }

    @Override
    public CommitResult requestCancel(String runId, Instant now, List<EventDraft> drafts) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE agent_run SET state = 'CANCELLED', cancel_requested = TRUE, "
                                + "lease_owner = NULL, lease_until = NULL, next_run_at = NULL, "
                                + "version = version + 1, updated_at = ? "
                                + "WHERE run_id = ? AND state NOT IN ('COMPLETED','PARTIAL','FAILED','CANCELLED')")) {
                    setTimestamp(ps, 1, now);
                    ps.setString(2, runId);
                    int updated = ps.executeUpdate();
                    List<EventRecord> committed = updated == 1 ? appendEvents(conn, runId, drafts, now) : List.of();
                    RunRecord rec = findRunById(conn, runId).orElseThrow();
                    conn.commit();
                    return new CommitResult(rec, committed);
                }
            } catch (SQLException ex) {
                conn.rollback();
                throw new IllegalStateException("requestCancel failed", ex);
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("requestCancel connection failed", ex);
        }
    }

    @Override
    public StepRecord upsertStep(StepRecord step) {
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement update = conn.prepareStatement(
                    "UPDATE agent_step SET tool_name = ?, args_hash = ?, read_only = ?, is_async = ?, "
                            + "state = ?, remote_ticket_id = ?, evidence_json = ?, error_code = ?, updated_at = ? "
                            + "WHERE run_id = ? AND step_no = ?")) {
                update.setString(1, step.toolName());
                update.setString(2, step.argsHash());
                update.setBoolean(3, step.readOnly());
                update.setBoolean(4, step.async());
                update.setString(5, step.state().name());
                update.setString(6, step.remoteTicketId());
                update.setString(7, step.evidenceJson());
                update.setString(8, step.errorCode());
                setTimestamp(update, 9, step.updatedAt());
                update.setString(10, step.runId());
                update.setInt(11, step.stepNo());
                if (update.executeUpdate() == 0) {
                    try (PreparedStatement insert = conn.prepareStatement(
                            "INSERT INTO agent_step (run_id, step_no, tool_name, args_hash, read_only, is_async, "
                                    + "state, remote_ticket_id, evidence_json, error_code, created_at, updated_at) "
                                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                        insert.setString(1, step.runId());
                        insert.setInt(2, step.stepNo());
                        insert.setString(3, step.toolName());
                        insert.setString(4, step.argsHash());
                        insert.setBoolean(5, step.readOnly());
                        insert.setBoolean(6, step.async());
                        insert.setString(7, step.state().name());
                        insert.setString(8, step.remoteTicketId());
                        insert.setString(9, step.evidenceJson());
                        insert.setString(10, step.errorCode());
                        setTimestamp(insert, 11, step.createdAt());
                        setTimestamp(insert, 12, step.updatedAt());
                        insert.executeUpdate();
                    }
                }
            }
            return step;
        } catch (SQLException ex) {
            throw new IllegalStateException("upsertStep failed", ex);
        }
    }

    @Override
    public List<StepRecord> listSteps(String runId) {
        List<StepRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT run_id, step_no, tool_name, args_hash, read_only, is_async, state, "
                             + "remote_ticket_id, evidence_json, error_code, created_at, updated_at "
                             + "FROM agent_step WHERE run_id = ? ORDER BY step_no ASC")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new StepRecord(
                            rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4),
                            rs.getBoolean(5), rs.getBoolean(6), StepState.valueOf(rs.getString(7)),
                            rs.getString(8), rs.getString(9), rs.getString(10),
                            toInstant(rs.getTimestamp(11)), toInstant(rs.getTimestamp(12))
                    ));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("listSteps failed", ex);
        }
        return out;
    }

    /**
     * Inserts model call audit idempotently respecting {@code uk_model_call_key (run_id, decision_no, call_no, attempt)}.
     */
    @Override
    public void recordModelCall(ModelCallAuditRecord r) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO agent_model_call (run_id, decision_no, call_no, attempt, task_type, policy_version, "
                             + "prompt_version, input_hash, model_alias, resolved_model, effort, fallback_reason, "
                             + "elapsed_ms, input_tokens, output_tokens, cached_tokens, estimated_cost_usd, "
                             + "cost_status, error_category, created_at) "
                             + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, r.runId());
            ps.setInt(2, r.decisionNo());
            ps.setInt(3, r.callNo());
            ps.setInt(4, r.attempt());
            ps.setString(5, r.taskType());
            ps.setString(6, r.policyVersion());
            ps.setString(7, r.promptVersion());
            ps.setString(8, r.inputHash());
            ps.setString(9, r.modelAlias());
            ps.setString(10, r.resolvedModel());
            ps.setString(11, r.effort());
            ps.setString(12, r.fallbackReason());
            ps.setLong(13, r.elapsedMs());
            setLong(ps, 14, r.inputTokens());
            setLong(ps, 15, r.outputTokens());
            setLong(ps, 16, r.cachedTokens());
            ps.setBigDecimal(17, r.estimatedCostUsd());
            ps.setString(18, r.costStatus());
            ps.setString(19, r.errorCategory());
            setTimestamp(ps, 20, r.createdAt());
            ps.executeUpdate();
        } catch (SQLException ex) {
            // SQLState 23xxx indicates unique constraint violation on uk_model_call_key -> idempotent dedup
            if (ex.getSQLState() != null && ex.getSQLState().startsWith("23")) {
                return;
            }
            throw new IllegalStateException("recordModelCall failed", ex);
        }
    }

    @Override
    public List<ModelCallAuditRecord> listModelCalls(String runId) {
        List<ModelCallAuditRecord> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT run_id, decision_no, call_no, attempt, task_type, policy_version, prompt_version, "
                             + "input_hash, model_alias, resolved_model, effort, fallback_reason, elapsed_ms, "
                             + "input_tokens, output_tokens, cached_tokens, estimated_cost_usd, cost_status, "
                             + "error_category, created_at FROM agent_model_call WHERE run_id = ? ORDER BY id ASC")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ModelCallAuditRecord(
                            rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                            rs.getString(9), rs.getString(10), rs.getString(11), rs.getString(12),
                            rs.getLong(13), getNullableLong(rs, 14), getNullableLong(rs, 15),
                            getNullableLong(rs, 16), rs.getBigDecimal(17), rs.getString(18),
                            rs.getString(19), toInstant(rs.getTimestamp(20))
                    ));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("listModelCalls failed", ex);
        }
        return out;
    }

    @Override
    public List<EventRecord> listEventsAfter(String runId, long afterSeq, int limit) {
        try (Connection conn = dataSource.getConnection()) {
            return queryEventsAfter(conn, runId, afterSeq, limit);
        } catch (SQLException ex) {
            throw new IllegalStateException("listEventsAfter failed", ex);
        }
    }

    @Override
    public Optional<RunPollSnapshot> pollSnapshot(String runId, long afterSeq, int eventLimit) {
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Optional<RunRecord> runOpt = findRunById(conn, runId);
                if (runOpt.isEmpty()) {
                    conn.rollback();
                    return Optional.empty();
                }
                List<EventRecord> evs = queryEventsAfter(conn, runId, afterSeq, eventLimit);
                long lastSeq = queryMaxSeq(conn, runId);
                conn.commit();
                return Optional.of(new RunPollSnapshot(runOpt.get(), evs, lastSeq));
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("pollSnapshot failed", ex);
        }
    }

    @Override
    public void upsertRemoteCancelTicket(RemoteCancelTicket t) {
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement up = conn.prepareStatement(
                    "UPDATE agent_remote_cancel SET status = ?, attempts = ?, updated_at = ? WHERE ticket_id = ?")) {
                up.setString(1, t.status());
                up.setInt(2, t.attempts());
                setTimestamp(up, 3, t.updatedAt());
                up.setString(4, t.ticketId());
                if (up.executeUpdate() == 0) {
                    try (PreparedStatement ins = conn.prepareStatement(
                            "INSERT INTO agent_remote_cancel (ticket_id, run_id, step_no, tool_name, "
                                    + "remote_ticket_id, status, attempts, created_at, updated_at) "
                                    + "VALUES (?,?,?,?,?,?,?,?,?)")) {
                        ins.setString(1, t.ticketId());
                        ins.setString(2, t.runId());
                        ins.setInt(3, t.stepNo());
                        ins.setString(4, t.toolName());
                        ins.setString(5, t.remoteTicketId());
                        ins.setString(6, t.status());
                        ins.setInt(7, t.attempts());
                        setTimestamp(ins, 8, t.createdAt());
                        setTimestamp(ins, 9, t.updatedAt());
                        ins.executeUpdate();
                    }
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("upsertRemoteCancelTicket failed", ex);
        }
    }

    @Override
    public List<RemoteCancelTicket> listPendingRemoteCancels(int limit) {
        List<RemoteCancelTicket> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT ticket_id, run_id, step_no, tool_name, remote_ticket_id, status, attempts, created_at, updated_at "
                             + "FROM agent_remote_cancel WHERE status = 'PENDING' ORDER BY created_at ASC")) {
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new RemoteCancelTicket(
                            rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getInt(7),
                            toInstant(rs.getTimestamp(8)), toInstant(rs.getTimestamp(9))
                    ));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("listPendingRemoteCancels failed", ex);
        }
        return out;
    }

    private Optional<RunRecord> findRunById(Connection conn, String runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM agent_run WHERE run_id = ?")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRun(rs)) : Optional.empty();
            }
        }
    }

    private Optional<RunRecord> findByIdempotencyKey(Connection conn, String tenantId, String ownerId, String reqId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM agent_run WHERE tenant_id = ? AND owner_id = ? AND client_request_id = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, ownerId);
            ps.setString(3, reqId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRun(rs)) : Optional.empty();
            }
        }
    }

    private List<EventRecord> appendEvents(Connection conn, String runId, List<EventDraft> drafts, Instant ts) throws SQLException {
        if (drafts == null || drafts.isEmpty()) return List.of();
        long seq = queryMaxSeq(conn, runId);
        List<EventRecord> inserted = new ArrayList<>(drafts.size());
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO agent_event (run_id, seq, event_type, payload_json, created_at) VALUES (?,?,?,?,?)")) {
            for (EventDraft d : drafts) {
                seq++;
                ps.setString(1, runId);
                ps.setLong(2, seq);
                ps.setString(3, d.eventType());
                ps.setString(4, d.payloadJson());
                setTimestamp(ps, 5, ts);
                ps.executeUpdate();
                inserted.add(new EventRecord(runId, seq, d.eventType(), d.payloadJson(), ts));
            }
        }
        return inserted;
    }

    private long queryMaxSeq(Connection conn, String runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COALESCE(MAX(seq), 0) FROM agent_event WHERE run_id = ?")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private List<EventRecord> queryEventsAfter(Connection conn, String runId, long afterSeq, int limit) throws SQLException {
        List<EventRecord> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT run_id, seq, event_type, payload_json, created_at "
                        + "FROM agent_event WHERE run_id = ? AND seq > ? ORDER BY seq ASC")) {
            ps.setString(1, runId);
            ps.setLong(2, afterSeq);
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new EventRecord(
                            rs.getString(1), rs.getLong(2), rs.getString(3),
                            rs.getString(4), toInstant(rs.getTimestamp(5))
                    ));
                }
            }
        }
        return out;
    }

    private static RunRecord mapRun(ResultSet rs) throws SQLException {
        return new RunRecord(
                rs.getString("run_id"),
                rs.getString("tenant_id"),
                rs.getString("owner_id"),
                rs.getString("session_id"),
                rs.getString("domain_id"),
                rs.getString("mode"),
                rs.getString("policy_version"),
                rs.getString("client_request_id"),
                rs.getString("request_fingerprint"),
                rs.getString("parent_run_id"),
                rs.getString("goal"),
                rs.getString("state_json"),
                rs.getString("budget_json"),
                RunState.valueOf(rs.getString("state")),
                rs.getLong("version"),
                rs.getString("lease_owner"),
                toInstant(rs.getTimestamp("lease_until")),
                toInstant(rs.getTimestamp("next_run_at")),
                toInstant(rs.getTimestamp("deadline")),
                rs.getBoolean("cancel_requested"),
                rs.getString("pending_question_id"),
                rs.getString("result_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private static void setTimestamp(PreparedStatement ps, int idx, Instant instant) throws SQLException {
        if (instant == null) ps.setNull(idx, Types.TIMESTAMP);
        else ps.setTimestamp(idx, Timestamp.from(instant));
    }

    private static void setLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) ps.setNull(idx, Types.BIGINT);
        else ps.setLong(idx, val);
    }

    private static Long getNullableLong(ResultSet rs, int idx) throws SQLException {
        long val = rs.getLong(idx);
        return rs.wasNull() ? null : val;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
