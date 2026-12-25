CREATE TABLE assistant_turn (
 id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(64) NOT NULL, owner_id VARCHAR(64) NOT NULL,
 goal VARCHAR(2000) NOT NULL, project VARCHAR(64) NOT NULL, session_id VARCHAR(64) NOT NULL, request_id VARCHAR(128) NOT NULL,
 created_at TIMESTAMP NOT NULL, state VARCHAR(32) NOT NULL, child_id VARCHAR(64), snapshot CLOB NOT NULL,
 UNIQUE(tenant_id,owner_id,project,request_id)
);
CREATE INDEX assistant_history ON assistant_turn(tenant_id,owner_id,session_id,created_at);
CREATE TABLE assistant_audit (
 turn_id VARCHAR(64) NOT NULL, recorded_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 operation VARCHAR(64) NOT NULL, outcome VARCHAR(64) NOT NULL
);
CREATE TABLE workspace_project_session (
 tenant_id VARCHAR(64) NOT NULL, owner_id VARCHAR(64) NOT NULL, domain_id VARCHAR(64) NOT NULL,
 session_id VARCHAR(64) NOT NULL, title VARCHAR(120), pinned BOOLEAN, archived BOOLEAN, removed BOOLEAN,
 PRIMARY KEY(tenant_id,owner_id,domain_id,session_id)
);
INSERT INTO workspace_project_session
 SELECT DISTINCT s.tenant_id,s.owner_id,r.domain_id,s.session_id,s.title,s.pinned,s.archived,s.removed
 FROM workspace_session s JOIN agent_run r USING (tenant_id,owner_id,session_id);
