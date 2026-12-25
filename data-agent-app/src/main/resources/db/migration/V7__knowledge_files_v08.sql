-- V7: v0.8 企业知识库、文档分块索引、上传文件、生成成果文件与引用溯源（多租户隔离）

CREATE TABLE IF NOT EXISTS agent_knowledge_base (
    kb_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    scope VARCHAR(24) NOT NULL,
    project_id VARCHAR(64),
    name VARCHAR(128) NOT NULL,
    description VARCHAR(512),
    doc_count INT NOT NULL DEFAULT 0,
    chunk_count INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (kb_id)
);
CREATE INDEX IF NOT EXISTS idx_kb_tenant_scope ON agent_knowledge_base (tenant_id, scope, project_id, owner_id);

CREATE TABLE IF NOT EXISTS agent_knowledge_doc (
    doc_id VARCHAR(64) NOT NULL,
    kb_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    title VARCHAR(200) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    file_ext VARCHAR(24) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    content_sha256 VARCHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL DEFAULT 0,
    version_no INT NOT NULL DEFAULT 1,
    status VARCHAR(24) NOT NULL DEFAULT 'READY',
    summary VARCHAR(512),
    chunk_count INT NOT NULL DEFAULT 0,
    meta_json CLOB,
    file_id VARCHAR(64),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (doc_id)
);
CREATE INDEX IF NOT EXISTS idx_kdoc_kb ON agent_knowledge_doc (kb_id, tenant_id, created_at);
CREATE INDEX IF NOT EXISTS idx_kdoc_owner ON agent_knowledge_doc (tenant_id, owner_id, file_name);

CREATE TABLE IF NOT EXISTS agent_knowledge_chunk (
    chunk_id VARCHAR(64) NOT NULL,
    doc_id VARCHAR(64) NOT NULL,
    kb_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    chunk_index INT NOT NULL,
    heading_path VARCHAR(256),
    location_label VARCHAR(128),
    content CLOB NOT NULL,
    token_count INT NOT NULL DEFAULT 0,
    terms_json CLOB,
    vector_json CLOB,
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (chunk_id)
);
CREATE INDEX IF NOT EXISTS idx_kchunk_doc ON agent_knowledge_chunk (doc_id, chunk_index);
CREATE INDEX IF NOT EXISTS idx_kchunk_tenant_kb ON agent_knowledge_chunk (tenant_id, kb_id);

CREATE TABLE IF NOT EXISTS agent_uploaded_file (
    file_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    project_id VARCHAR(64),
    file_name VARCHAR(255) NOT NULL,
    file_ext VARCHAR(24) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    size_bytes BIGINT NOT NULL DEFAULT 0,
    content_sha256 VARCHAR(64) NOT NULL,
    storage_path VARCHAR(512) NOT NULL,
    tabular BOOLEAN NOT NULL DEFAULT FALSE,
    schema_json CLOB,
    stats_json CLOB,
    preview_json CLOB,
    kb_doc_id VARCHAR(64),
    status VARCHAR(24) NOT NULL DEFAULT 'READY',
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (file_id)
);
CREATE INDEX IF NOT EXISTS idx_ufile_owner ON agent_uploaded_file (tenant_id, owner_id, created_at);

CREATE TABLE IF NOT EXISTS agent_artifact_file (
    artifact_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    source_run_id VARCHAR(64),
    file_name VARCHAR(255) NOT NULL,
    format VARCHAR(16) NOT NULL,
    mime_type VARCHAR(128) NOT NULL,
    size_bytes BIGINT NOT NULL DEFAULT 0,
    storage_path VARCHAR(512) NOT NULL,
    summary VARCHAR(512),
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (artifact_id)
);
CREATE INDEX IF NOT EXISTS idx_afile_owner ON agent_artifact_file (tenant_id, owner_id, created_at);

CREATE TABLE IF NOT EXISTS agent_turn_citation (
    citation_id VARCHAR(64) NOT NULL,
    turn_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    kb_id VARCHAR(64),
    doc_id VARCHAR(64) NOT NULL,
    chunk_id VARCHAR(64),
    doc_title VARCHAR(200) NOT NULL,
    doc_version INT NOT NULL DEFAULT 1,
    location_label VARCHAR(128),
    heading_path VARCHAR(256),
    snippet CLOB NOT NULL,
    score DOUBLE NOT NULL DEFAULT 0.0,
    created_at TIMESTAMP NOT NULL,
    PRIMARY KEY (citation_id)
);
CREATE INDEX IF NOT EXISTS idx_tcit_turn ON agent_turn_citation (turn_id, tenant_id, owner_id);
