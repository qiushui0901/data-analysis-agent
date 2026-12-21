CREATE TABLE agent_session (
 tenant_id VARCHAR(64) NOT NULL, owner_id VARCHAR(64) NOT NULL, session_id VARCHAR(64) NOT NULL,
 payload CLOB NOT NULL, PRIMARY KEY(tenant_id,owner_id,session_id)
);
CREATE TABLE agent_experience (
 id VARCHAR(128) PRIMARY KEY, scope_name VARCHAR(24) NOT NULL, status VARCHAR(24) NOT NULL,
 tenant_id VARCHAR(64), user_id VARCHAR(64), revision INT NOT NULL, payload CLOB NOT NULL
);
CREATE INDEX idx_active_exp ON agent_experience(status,tenant_id,user_id);
CREATE INDEX idx_history ON agent_run(tenant_id,owner_id,created_at);
