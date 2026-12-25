package io.dataanaagent.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.learning.*;
import io.dataanaagent.learning.model.*;
import io.dataanaagent.spi.storage.*;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class JdbcContext implements SessionStore, ExperienceStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    JdbcContext(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Context serialization failed", e); }
    }

    private <T> List<T> read(Class<T> type, String sql, Object... args) {
        return db.query(sql, (rs, n) -> {
            try { return json.readValue(rs.getString(1), type); }
            catch (JsonProcessingException e) { throw new IllegalStateException("Invalid stored context", e); }
        }, args);
    }

    private static final String KEY = " WHERE tenant_id=? AND owner_id=? AND session_id=?";

    public Optional<SessionMemory> load(String tenant, String owner, String session) {
        return read(SessionMemory.class, "SELECT payload FROM agent_session" + KEY, tenant, owner, session)
                .stream().findFirst();
    }

    public void save(SessionMemory m) {
        db.update("MERGE INTO agent_session (tenant_id,owner_id,session_id,payload) KEY(tenant_id,owner_id,session_id) VALUES(?,?,?,?)",
                m.tenantId(), m.ownerId(), m.sessionId(), encode(m));
    }

    public void delete(String tenant, String owner, String session) {
        db.update("DELETE FROM agent_session" + KEY, tenant, owner, session);
    }

    public void save(Experience e) {
        db.update("INSERT INTO agent_experience(id,scope_name,status,tenant_id,user_id,revision,payload) VALUES(?,?,?,?,?,?,?)",
                e.id(), e.scope().name(), e.status().name(), e.tenantId(), e.userId(), e.version(), encode(e));
    }

    public Optional<Experience> findById(String id) {
        return read(Experience.class, "SELECT payload FROM agent_experience WHERE id=?", id).stream().findFirst();
    }

    public Experience transitionStatus(String id, ExperienceStatus status) {
        var old = findById(id).orElseThrow(() -> new IllegalArgumentException("Unknown experience"));
        var next = InMemoryExperienceStore.transition(old, status);
        if (db.update("UPDATE agent_experience SET status=?,revision=?,payload=? WHERE id=? AND revision=?",
                status.name(), next.version(), encode(next), id, old.version()) != 1)
            throw new ConcurrentModificationException("Experience changed");
        return next;
    }

    public List<Experience> listByScope(ExperienceScope scope) {
        return read(Experience.class, "SELECT payload FROM agent_experience WHERE scope_name=?", scope.name());
    }

    public List<Experience> queryActive(String tenant, String domain, String project, String user, Instant now) {
        var ts = now == null ? Instant.now() : now;
        return read(Experience.class, """
                SELECT payload FROM agent_experience WHERE status='ACTIVE'
                AND (tenant_id IS NULL OR tenant_id=?) AND (user_id IS NULL OR user_id=?)
                """, tenant, user).stream().filter(e -> !e.isExpired(ts)
                && InMemoryExperienceStore.matchesScope(e, tenant, domain, project, user)).toList();
    }

    record Item(String runId, String domainId, String sessionId, String goal, String state, Instant createdAt,
                String title, boolean pinned, boolean archived) {}

    List<Item> history(AgentSettings.Account a, int offset) {
        return db.query("""
                SELECT r.run_id,r.domain_id,r.session_id,r.goal,r.state,r.created_at,s.title,s.pinned,s.archived
                FROM (
                  SELECT run_id,domain_id,session_id,goal,state,created_at,tenant_id,owner_id FROM agent_run
                  WHERE NOT EXISTS (SELECT 1 FROM assistant_turn t WHERE t.child_id=agent_run.run_id)
                  UNION ALL
                  SELECT id,project,session_id,goal,state,created_at,tenant_id,owner_id FROM assistant_turn
                ) r LEFT JOIN workspace_project_session s USING (tenant_id,owner_id,domain_id,session_id)
                WHERE r.tenant_id=? AND r.owner_id=? AND COALESCE(s.removed,FALSE)=FALSE
                AND (r.domain_id IN ('ecommerce','saas','general') OR EXISTS (
                  SELECT 1 FROM agent_datasource ds WHERE ds.tenant_id=r.tenant_id AND ds.owner_id=r.owner_id
                  AND ds.datasource_id=r.domain_id))
                ORDER BY r.created_at DESC,r.run_id DESC LIMIT 50 OFFSET ?
                """, (rs,n) -> new Item(rs.getString(1),rs.getString(2),rs.getString(3),
                rs.getString(4),rs.getString(5),rs.getTimestamp(6).toInstant(),rs.getString(7),
                rs.getBoolean(8),rs.getBoolean(9)), a.tenant(), a.name(), offset);
    }

    void organize(AgentSettings.Account a, String domain, String session, Runs.Organization o) {
        db.update("""
                MERGE INTO workspace_project_session (tenant_id,owner_id,domain_id,session_id,title,pinned,archived,removed)
                KEY(tenant_id,owner_id,domain_id,session_id) VALUES(?,?,?,?,?,?,?,?)
                """, a.tenant(), a.name(), domain, session, o.title(), o.pinned(), o.archived(), o.removed());
    }

    void appendChart(String id, Runs.ChartEdit edit) {
        db.update("INSERT INTO workspace_chart(run_id,prompt,kind,evidence_index) VALUES(?,?,?,?)",
                id, edit.prompt(), edit.kind(), edit.index());
    }

    List<Runs.ChartEdit> charts(String id) {
        return db.query("SELECT prompt,kind,evidence_index FROM workspace_chart WHERE run_id=? ORDER BY revision",
                (rs,n) -> new Runs.ChartEdit(rs.getString(1),rs.getString(2),rs.getInt(3)), id);
    }
}
