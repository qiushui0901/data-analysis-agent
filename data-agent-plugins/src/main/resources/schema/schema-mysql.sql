-- Canonical DDL schema for DataAnaAgent durable storage (MySQL 8.0+ dialect)
-- Includes uk_model_call_key (run_id, decision_no, call_no, attempt) and uk_agent_run_tenant_owner_req.

CREATE TABLE IF NOT EXISTS agent_run (
    run_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    domain_id VARCHAR(64) NOT NULL,
    mode VARCHAR(16) NOT NULL,
    policy_version VARCHAR(64) NOT NULL,
    client_request_id VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(128) NOT NULL,
    parent_run_id VARCHAR(64) NULL,
    goal VARCHAR(2000) NOT NULL,
    state_json LONGTEXT NOT NULL,
    budget_json LONGTEXT NOT NULL,
    state VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    lease_owner VARCHAR(128) NULL,
    lease_until DATETIME(3) NULL,
    next_run_at DATETIME(3) NULL,
    deadline DATETIME(3) NULL,
    cancel_requested TINYINT(1) NOT NULL DEFAULT 0,
    pending_question_id VARCHAR(64) NULL,
    result_json LONGTEXT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (run_id),
    UNIQUE KEY uk_agent_run_tenant_owner_req (tenant_id, owner_id, client_request_id),
    KEY idx_agent_run_schedule (state, next_run_at),
    KEY idx_agent_run_lease (state, lease_until),
    KEY idx_agent_run_session (tenant_id, owner_id, session_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_step (
    run_id VARCHAR(64) NOT NULL,
    step_no INT NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    args_hash VARCHAR(128) NOT NULL,
    read_only TINYINT(1) NOT NULL DEFAULT 1,
    is_async TINYINT(1) NOT NULL DEFAULT 0,
    state VARCHAR(24) NOT NULL,
    remote_ticket_id VARCHAR(128) NULL,
    evidence_json LONGTEXT NULL,
    error_code VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (run_id, step_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_event (
    run_id VARCHAR(64) NOT NULL,
    seq BIGINT NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (run_id, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_model_call (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    run_id VARCHAR(64) NOT NULL,
    decision_no INT NOT NULL,
    call_no INT NOT NULL,
    attempt INT NOT NULL,
    task_type VARCHAR(32) NOT NULL,
    policy_version VARCHAR(64) NOT NULL,
    prompt_version VARCHAR(64) NOT NULL,
    input_hash VARCHAR(64) NULL,
    model_alias VARCHAR(32) NOT NULL,
    resolved_model VARCHAR(128) NOT NULL,
    effort VARCHAR(32) NULL,
    fallback_reason VARCHAR(64) NULL,
    elapsed_ms BIGINT NOT NULL DEFAULT 0,
    input_tokens BIGINT NULL,
    output_tokens BIGINT NULL,
    cached_tokens BIGINT NULL,
    estimated_cost_usd DECIMAL(18,8) NULL,
    cost_status VARCHAR(24) NOT NULL,
    error_category VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_call_key (run_id, decision_no, call_no, attempt),
    KEY idx_agent_model_call_run (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_remote_cancel (
    ticket_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    step_no INT NOT NULL,
    tool_name VARCHAR(64) NOT NULL,
    remote_ticket_id VARCHAR(128) NOT NULL,
    status VARCHAR(24) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (ticket_id),
    KEY idx_agent_remote_cancel_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
