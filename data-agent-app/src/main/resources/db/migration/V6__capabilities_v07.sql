-- V6: v0.7 能力扩展体系（统一工具注册状态与审计、技能管理、MCP 连接器配置）

CREATE TABLE IF NOT EXISTS agent_tool_state (
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    tool_id VARCHAR(128) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, owner_id, tool_id)
);

CREATE TABLE IF NOT EXISTS agent_tool_audit (
    audit_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    turn_id VARCHAR(64),
    tool_id VARCHAR(128) NOT NULL,
    source_type VARCHAR(24) NOT NULL,
    risk_level VARCHAR(8) NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    detail VARCHAR(1000),
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (audit_id)
);
CREATE INDEX IF NOT EXISTS idx_tool_audit_owner ON agent_tool_audit (tenant_id, owner_id, created_at);

CREATE TABLE IF NOT EXISTS agent_skill_config (
    skill_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    summary VARCHAR(512) NOT NULL,
    builtin BOOLEAN NOT NULL DEFAULT FALSE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    payload_json CLOB NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, owner_id, skill_id)
);

CREATE TABLE IF NOT EXISTS agent_mcp_connector (
    connector_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    description VARCHAR(512),
    transport_type VARCHAR(24) NOT NULL,
    endpoint_or_command VARCHAR(512) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    status VARCHAR(24) NOT NULL DEFAULT 'UNVERIFIED',
    timeout_ms INT NOT NULL DEFAULT 5000,
    allowed_tools_json CLOB NOT NULL,
    allowed_roles_json CLOB NOT NULL,
    allow_external_network BOOLEAN NOT NULL DEFAULT FALSE,
    last_health_status VARCHAR(24),
    last_health_message VARCHAR(512),
    synced_tools_json CLOB,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (connector_id)
);
CREATE INDEX IF NOT EXISTS idx_mcp_owner ON agent_mcp_connector (tenant_id, owner_id, created_at);
