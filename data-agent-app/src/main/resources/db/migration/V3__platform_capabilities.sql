-- V3: Model Management Center, Data Source Management, Auto DB Understanding & Semantic Layer,
-- Agent Trace, User Feedback/RSI Correction, and Benchmark Evaluation persistence.

CREATE TABLE IF NOT EXISTS agent_model_config (
    model_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    provider_type VARCHAR(32) NOT NULL,
    base_url VARCHAR(512),
    model_name VARCHAR(128) NOT NULL,
    api_key_encrypted CLOB,
    api_key_masked VARCHAR(64),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    supports_streaming BOOLEAN NOT NULL DEFAULT TRUE,
    supports_tools BOOLEAN NOT NULL DEFAULT TRUE,
    supports_json BOOLEAN NOT NULL DEFAULT TRUE,
    max_context_tokens INT NOT NULL DEFAULT 32768,
    max_output_tokens INT NOT NULL DEFAULT 4096,
    timeout_ms INT NOT NULL DEFAULT 30000,
    input_price_per_m DECIMAL(18,6) NOT NULL DEFAULT 1.0,
    output_price_per_m DECIMAL(18,6) NOT NULL DEFAULT 3.0,
    last_test_status VARCHAR(24),
    last_test_latency_ms BIGINT,
    last_test_message VARCHAR(512),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (model_id)
);
CREATE INDEX IF NOT EXISTS idx_model_cfg_owner ON agent_model_config (tenant_id, owner_id, enabled);

CREATE TABLE IF NOT EXISTS agent_model_role_binding (
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    role_name VARCHAR(32) NOT NULL,
    primary_model_id VARCHAR(64),
    fallback_model_ids_json CLOB NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, owner_id, role_name)
);

CREATE TABLE IF NOT EXISTS agent_datasource (
    datasource_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    source_type VARCHAR(24) NOT NULL,
    host VARCHAR(255),
    port INT,
    database_name VARCHAR(128),
    jdbc_url VARCHAR(512),
    username VARCHAR(128),
    password_encrypted CLOB,
    password_masked VARCHAR(64),
    extra_params_json CLOB,
    storage_path VARCHAR(512),
    status VARCHAR(24) NOT NULL,
    last_error VARCHAR(512),
    table_count INT NOT NULL DEFAULT 0,
    column_count INT NOT NULL DEFAULT 0,
    row_count BIGINT NOT NULL DEFAULT 0,
    file_count INT NOT NULL DEFAULT 0,
    metadata_json CLOB,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (datasource_id)
);
CREATE INDEX IF NOT EXISTS idx_datasource_owner ON agent_datasource (tenant_id, owner_id, created_at);

CREATE TABLE IF NOT EXISTS agent_semantic_item (
    item_id VARCHAR(64) NOT NULL,
    datasource_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    item_type VARCHAR(24) NOT NULL,
    name VARCHAR(128) NOT NULL,
    status VARCHAR(24) NOT NULL,
    confidence DOUBLE NOT NULL DEFAULT 0.8,
    source_origin VARCHAR(32) NOT NULL,
    payload_json CLOB NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (item_id)
);
CREATE INDEX IF NOT EXISTS idx_semantic_ds ON agent_semantic_item (datasource_id, tenant_id, owner_id, status);

CREATE TABLE IF NOT EXISTS agent_trace_node (
    node_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    seq INT NOT NULL,
    node_type VARCHAR(32) NOT NULL,
    title VARCHAR(256) NOT NULL,
    status VARCHAR(24) NOT NULL,
    start_offset_ms BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    input_summary CLOB,
    output_summary CLOB,
    tool_name VARCHAR(64),
    tool_args_json CLOB,
    sql_text CLOB,
    result_summary CLOB,
    model_alias VARCHAR(64),
    resolved_model VARCHAR(128),
    input_tokens BIGINT,
    output_tokens BIGINT,
    estimated_cost_usd DECIMAL(18,8),
    evidence_ids_json CLOB,
    error_message VARCHAR(1024),
    retry_count INT NOT NULL DEFAULT 0,
    plan_change_reason VARCHAR(512),
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (node_id)
);
CREATE INDEX IF NOT EXISTS idx_trace_run ON agent_trace_node (run_id, seq);
CREATE INDEX IF NOT EXISTS idx_trace_owner ON agent_trace_node (tenant_id, owner_id, created_at);

CREATE TABLE IF NOT EXISTS agent_feedback (
    feedback_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    domain_id VARCHAR(64) NOT NULL,
    rating VARCHAR(24) NOT NULL,
    target_conclusion VARCHAR(512),
    correction_text CLOB NOT NULL,
    experience_id VARCHAR(128),
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (feedback_id)
);
CREATE INDEX IF NOT EXISTS idx_feedback_run ON agent_feedback (run_id, tenant_id, owner_id);

CREATE TABLE IF NOT EXISTS agent_benchmark_run (
    bench_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    suite_name VARCHAR(128) NOT NULL,
    total_cases INT NOT NULL,
    passed_cases INT NOT NULL,
    metrics_json CLOB NOT NULL,
    details_json CLOB NOT NULL,
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (bench_id)
);
CREATE INDEX IF NOT EXISTS idx_benchmark_owner ON agent_benchmark_run (tenant_id, owner_id, created_at);
