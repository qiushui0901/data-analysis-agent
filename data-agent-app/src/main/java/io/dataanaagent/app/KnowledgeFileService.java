package io.dataanaagent.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.app.DocumentIngestionEngine.ColumnProfile;
import io.dataanaagent.app.DocumentIngestionEngine.IngestedDocument;
import io.dataanaagent.app.DocumentIngestionEngine.ParsedChunk;
import io.dataanaagent.app.DocumentIngestionEngine.TabularProfile;
import io.dataanaagent.app.HybridRetrievalService.IndexedChunk;
import io.dataanaagent.app.HybridRetrievalService.RankedHit;
import io.dataanaagent.app.ToolRegistryService.RiskLevel;
import io.dataanaagent.app.ToolRegistryService.SourceType;
import io.dataanaagent.core.evidence.StructuredReport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * v0.8 企业知识库、文档分块索引、文件中心与成果导出统一服务（严格多租户与作用域隔离）。
 */
@Service
class KnowledgeFileService {

    enum Scope { PERSONAL, PROJECT, ORG }

    record KnowledgeBaseView(
            String kbId,
            String scope,
            String projectId,
            String name,
            String description,
            String ownerId,
            boolean owned,
            int docCount,
            int chunkCount,
            Instant createdAt,
            Instant updatedAt
    ) {}

    record KnowledgeDocView(
            String docId,
            String kbId,
            String title,
            String fileName,
            String fileExt,
            String mimeType,
            String sha256,
            long sizeBytes,
            int versionNo,
            String status,
            String summary,
            int chunkCount,
            Map<String, Object> metadata,
            String fileId,
            boolean owned,
            Instant createdAt,
            Instant updatedAt
    ) {}

    record ChunkView(
            String chunkId,
            int chunkIndex,
            String headingPath,
            String locationLabel,
            String content,
            int tokenCount
    ) {}

    record KnowledgeDocDetail(
            KnowledgeDocView doc,
            List<ChunkView> chunks
    ) {}

    record UploadedFileView(
            String fileId,
            String projectId,
            String fileName,
            String fileExt,
            String mimeType,
            long sizeBytes,
            String sha256,
            boolean tabular,
            String kbDocId,
            String status,
            Instant createdAt
    ) {}

    record UploadedFileDetail(
            UploadedFileView file,
            TabularProfile tabular,
            List<ChunkView> excerptChunks
    ) {}

    record ArtifactFileView(
            String artifactId,
            String sourceRunId,
            String fileName,
            String format,
            String mimeType,
            long sizeBytes,
            String summary,
            Instant createdAt
    ) {}

    record CitationView(
            String citationId,
            String kbId,
            String docId,
            String chunkId,
            String docTitle,
            int docVersion,
            String locationLabel,
            String headingPath,
            String snippet,
            double score
    ) {}

    record BinaryPayload(String fileName, String mimeType, byte[] bytes) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DocumentIngestionEngine ingestion;
    private final HybridRetrievalService retrieval;
    private final DataSourceService dataSources;
    private final ToolRegistryService toolRegistry;
    private final AgentSettings settings;
    private final Clock clock;

    KnowledgeFileService(JdbcTemplate db, ObjectMapper json, DocumentIngestionEngine ingestion,
                         HybridRetrievalService retrieval, DataSourceService dataSources,
                         ToolRegistryService toolRegistry, AgentSettings settings, Clock clock) {
        this.db = db;
        this.json = json;
        this.ingestion = ingestion;
        this.retrieval = retrieval;
        this.dataSources = dataSources;
        this.toolRegistry = toolRegistry;
        this.settings = settings;
        this.clock = clock;
    }

    // ==================== 知识库管理（个人 / 项目 / 企业公共） ====================

    private void ensureDefaultKnowledgeBases(AgentSettings.Account account) {
        String personalId = defaultPersonalKbId(account);
        Integer cnt = db.queryForObject(
                "SELECT COUNT(*) FROM agent_knowledge_base WHERE kb_id = ?", Integer.class, personalId);
        if (cnt == null || cnt == 0) {
            Timestamp now = Timestamp.from(clock.instant());
            db.update("""
                    MERGE INTO agent_knowledge_base (
                        kb_id, tenant_id, owner_id, scope, project_id, name, description,
                        doc_count, chunk_count, created_at, updated_at
                    ) KEY (kb_id) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?)
                    """, personalId, account.tenant(), account.name(), Scope.PERSONAL.name(),
                    null, "个人知识库", "仅当前账号可见的个人文档与笔记", now, now);
        }
        String orgId = defaultOrgKbId(account.tenant());
        Integer orgCnt = db.queryForObject(
                "SELECT COUNT(*) FROM agent_knowledge_base WHERE kb_id = ?", Integer.class, orgId);
        if (orgCnt == null || orgCnt == 0) {
            Timestamp now = Timestamp.from(clock.instant());
            db.update("""
                    MERGE INTO agent_knowledge_base (
                        kb_id, tenant_id, owner_id, scope, project_id, name, description,
                        doc_count, chunk_count, created_at, updated_at
                    ) KEY (kb_id) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?)
                    """, orgId, account.tenant(), account.name(), Scope.ORG.name(),
                    null, "企业公共知识库", "同租户内共享的企业规范、指标口径与模板", now, now);
        }
    }

    static String defaultPersonalKbId(AgentSettings.Account account) {
        String key = "personal:" + account.tenant() + ":" + account.name();
        return "kb_p_" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 10);
    }

    static String defaultOrgKbId(String tenantId) {
        String key = "org:" + tenantId;
        return "kb_o_" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 10);
    }

    List<KnowledgeBaseView> listVisibleBases(AgentSettings.Account account) {
        ensureDefaultKnowledgeBases(account);
        List<KnowledgeBaseView> all = db.query("""
                SELECT kb_id, scope, project_id, name, description, owner_id,
                       doc_count, chunk_count, created_at, updated_at
                FROM agent_knowledge_base
                WHERE tenant_id = ?
                ORDER BY created_at ASC
                """, (rs, i) -> new KnowledgeBaseView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), account.name().equals(rs.getString(6)),
                rs.getInt(7), rs.getInt(8),
                rs.getTimestamp(9).toInstant(), rs.getTimestamp(10).toInstant()
        ), account.tenant());
        return all.stream().filter(kb -> canReadBase(account, kb)).toList();
    }

    KnowledgeBaseView createBase(AgentSettings.Account account, String name, String scopeRaw,
                                 String projectId, String description) {
        ensureDefaultKnowledgeBases(account);
        if (name == null || name.isBlank() || name.trim().length() > 120) {
            throw new IllegalArgumentException("知识库名称不能为空且不超过 120 字");
        }
        Scope scope = parseScope(scopeRaw);
        String proj = null;
        if (scope == Scope.PROJECT) {
            if (projectId == null || projectId.isBlank() || "general".equals(projectId)) {
                throw new IllegalArgumentException("项目作用域知识库必须指定有效的项目/数据源 ID");
            }
            if (!dataSources.canAccessDomain(account.tenant(), account.name(), projectId.trim())) {
                throw new SecurityException("无权访问该项目：" + projectId);
            }
            proj = projectId.trim();
        }
        String kbId = "kb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO agent_knowledge_base (
                    kb_id, tenant_id, owner_id, scope, project_id, name, description,
                    doc_count, chunk_count, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?)
                """, kbId, account.tenant(), account.name(), scope.name(), proj,
                name.trim(), description == null ? "" : description.trim(), now, now);
        return getReadableBase(account, kbId);
    }

    void deleteBase(AgentSettings.Account account, String kbId) {
        KnowledgeBaseView kb = getReadableBase(account, kbId);
        if (!kb.owned()) throw new SecurityException("仅知识库创建者可删除该知识库");
        if (kbId.equals(defaultPersonalKbId(account)) || kbId.equals(defaultOrgKbId(account.tenant()))) {
            throw new IllegalArgumentException("默认知识库不可删除");
        }
        db.update("DELETE FROM agent_knowledge_chunk WHERE kb_id = ? AND tenant_id = ?", kbId, account.tenant());
        db.update("DELETE FROM agent_knowledge_doc WHERE kb_id = ? AND tenant_id = ?", kbId, account.tenant());
        db.update("DELETE FROM agent_knowledge_base WHERE kb_id = ? AND tenant_id = ? AND owner_id = ?",
                kbId, account.tenant(), account.name());
    }

    // ==================== 文档入库、分块、查看与删除 ====================

    KnowledgeDocView ingestDocument(AgentSettings.Account account, String kbId, String titleOverride,
                                    String rawFileName, byte[] bytes, String linkedFileId) {
        ensureDefaultKnowledgeBases(account);
        String targetKb = (kbId == null || kbId.isBlank()) ? defaultPersonalKbId(account) : kbId.trim();
        KnowledgeBaseView kb = getReadableBase(account, targetKb);
        if (Scope.PERSONAL.name().equals(kb.scope()) && !kb.owned()) {
            throw new SecurityException("无权向他人个人知识库写入文档");
        }
        if (Scope.PROJECT.name().equals(kb.scope()) && kb.projectId() != null
                && !dataSources.canAccessDomain(account.tenant(), account.name(), kb.projectId())) {
            throw new SecurityException("无权访问该项目知识库");
        }

        IngestedDocument parsed = ingestion.ingest(rawFileName, bytes);
        String docTitle = (titleOverride != null && !titleOverride.isBlank())
                ? titleOverride.trim() : stripExt(parsed.cleanFileName());
        if (docTitle.length() > 190) docTitle = docTitle.substring(0, 190);

        Integer prevVer = db.queryForObject("""
                SELECT COALESCE(MAX(version_no), 0) FROM agent_knowledge_doc
                WHERE kb_id = ? AND tenant_id = ? AND file_name = ?
                """, Integer.class, targetKb, account.tenant(), parsed.cleanFileName());
        int nextVersion = (prevVer == null ? 0 : prevVer) + 1;

        String docId = "doc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO agent_knowledge_doc (
                    doc_id, kb_id, tenant_id, owner_id, title, file_name, file_ext, mime_type,
                    content_sha256, size_bytes, version_no, status, summary, chunk_count,
                    meta_json, file_id, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'READY', ?, ?, ?, ?, ?, ?)
                """,
                docId, targetKb, account.tenant(), account.name(), docTitle,
                parsed.cleanFileName(), parsed.ext(), parsed.mimeType(),
                parsed.sha256(), parsed.sizeBytes(), nextVersion,
                parsed.summary(), parsed.chunks().size(), writeJson(parsed.metadata()),
                linkedFileId, now, now);

        for (ParsedChunk chunk : parsed.chunks()) {
            String chunkId = "chk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String indexText = docTitle + " " + chunk.headingPath() + " " + chunk.content();
            Map<String, Integer> tf = retrieval.extractTermFrequencies(indexText);
            int tokenCount = tf.values().stream().mapToInt(Integer::intValue).sum();
            double[] vec = retrieval.embed(indexText);
            db.update("""
                    INSERT INTO agent_knowledge_chunk (
                        chunk_id, doc_id, kb_id, tenant_id, owner_id, chunk_index,
                        heading_path, location_label, content, token_count,
                        terms_json, vector_json, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    chunkId, docId, targetKb, account.tenant(), account.name(), chunk.index(),
                    truncate(chunk.headingPath(), 250), truncate(chunk.locationLabel(), 120),
                    chunk.content(), tokenCount, writeJson(tf), writeJson(vec), now);
        }
        refreshBaseStats(targetKb, account.tenant());
        return getDocDetail(account, docId).doc();
    }

    List<KnowledgeDocView> listDocs(AgentSettings.Account account, String kbId) {
        ensureDefaultKnowledgeBases(account);
        if (kbId != null && !kbId.isBlank()) {
            getReadableBase(account, kbId.trim());
            return queryDocsBySql("""
                    SELECT d.doc_id, d.kb_id, d.title, d.file_name, d.file_ext, d.mime_type,
                           d.content_sha256, d.size_bytes, d.version_no, d.status, d.summary,
                           d.chunk_count, d.meta_json, d.file_id, d.owner_id, d.created_at, d.updated_at
                    FROM agent_knowledge_doc d
                    WHERE d.tenant_id = ? AND d.kb_id = ?
                    ORDER BY d.created_at DESC
                    """, account, account.tenant(), kbId.trim());
        }
        Set<String> visibleKbIds = new HashSet<>();
        for (KnowledgeBaseView kb : listVisibleBases(account)) visibleKbIds.add(kb.kbId());
        return queryDocsBySql("""
                SELECT d.doc_id, d.kb_id, d.title, d.file_name, d.file_ext, d.mime_type,
                       d.content_sha256, d.size_bytes, d.version_no, d.status, d.summary,
                       d.chunk_count, d.meta_json, d.file_id, d.owner_id, d.created_at, d.updated_at
                FROM agent_knowledge_doc d
                WHERE d.tenant_id = ?
                ORDER BY d.created_at DESC
                """, account, account.tenant()).stream()
                .filter(d -> visibleKbIds.contains(d.kbId())).toList();
    }

    KnowledgeDocDetail getDocDetail(AgentSettings.Account account, String docId) {
        List<KnowledgeDocView> rows = queryDocsBySql("""
                SELECT d.doc_id, d.kb_id, d.title, d.file_name, d.file_ext, d.mime_type,
                       d.content_sha256, d.size_bytes, d.version_no, d.status, d.summary,
                       d.chunk_count, d.meta_json, d.file_id, d.owner_id, d.created_at, d.updated_at
                FROM agent_knowledge_doc d
                WHERE d.tenant_id = ? AND d.doc_id = ?
                """, account, account.tenant(), docId);
        if (rows.isEmpty()) throw new NoSuchElementException("未找到文档：" + docId);
        KnowledgeDocView doc = rows.get(0);
        getReadableBase(account, doc.kbId()); // 验证知识库可读权限
        List<ChunkView> chunks = db.query("""
                SELECT chunk_id, chunk_index, heading_path, location_label, content, token_count
                FROM agent_knowledge_chunk
                WHERE doc_id = ? AND tenant_id = ?
                ORDER BY chunk_index ASC
                """, (rs, i) -> new ChunkView(
                rs.getString(1), rs.getInt(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getInt(6)
        ), docId, account.tenant());
        return new KnowledgeDocDetail(doc, chunks);
    }

    void deleteDoc(AgentSettings.Account account, String docId) {
        KnowledgeDocView doc = getDocDetail(account, docId).doc();
        if (!doc.owned()) throw new SecurityException("仅文档上传者可删除该文档");
        db.update("DELETE FROM agent_knowledge_chunk WHERE doc_id = ? AND tenant_id = ?", docId, account.tenant());
        db.update("DELETE FROM agent_knowledge_doc WHERE doc_id = ? AND tenant_id = ? AND owner_id = ?",
                docId, account.tenant(), account.name());
        refreshBaseStats(doc.kbId(), account.tenant());
    }

    // ==================== 多租户混合检索与引用溯源 ====================

    List<RankedHit> search(AgentSettings.Account account, String query, String domainId, String kbId, int topK) {
        long start = System.currentTimeMillis();
        ensureDefaultKnowledgeBases(account);
        Map<String, KnowledgeBaseView> readable = new LinkedHashMap<>();
        for (KnowledgeBaseView kb : listVisibleBases(account)) {
            if (kbId != null && !kbId.isBlank() && !kb.kbId().equals(kbId.trim())) continue;
            // 若指定了项目上下文，优先纳入个人库、企业公共库以及当前项目库
            if (kbId == null && Scope.PROJECT.name().equals(kb.scope())
                    && domainId != null && !domainId.equals("general")
                    && !domainId.equals(kb.projectId())) {
                continue;
            }
            readable.put(kb.kbId(), kb);
        }
        if (readable.isEmpty()) return List.of();

        List<IndexedChunk> candidates = new ArrayList<>();
        db.query("""
                SELECT c.chunk_id, c.doc_id, c.kb_id, d.title, d.version_no,
                       c.heading_path, c.location_label, c.content,
                       c.terms_json, c.token_count, c.vector_json
                FROM agent_knowledge_chunk c
                JOIN agent_knowledge_doc d ON d.doc_id = c.doc_id
                WHERE c.tenant_id = ?
                """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            String cKbId = rs.getString(3);
            KnowledgeBaseView kb = readable.get(cKbId);
            if (kb == null) return;
            candidates.add(new IndexedChunk(
                    rs.getString(1), rs.getString(2), cKbId, kb.name(), kb.scope(),
                    rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7),
                    rs.getString(8), readTermMap(rs.getString(9)), rs.getInt(10),
                    readVector(rs.getString(11))
            ));
        }, account.tenant());

        List<RankedHit> hits = retrieval.rank(query, candidates, Math.max(1, Math.min(20, topK)));
        toolRegistry.recordAudit(account, null, "builtin.kb.search", SourceType.BUILTIN, RiskLevel.L1,
                "COMPLETED", System.currentTimeMillis() - start,
                "query=" + truncate(query, 80) + ", hits=" + hits.size());
        return hits;
    }

    List<CitationView> saveTurnCitations(AgentSettings.Account account, String turnId, List<RankedHit> hits) {
        if (hits == null || hits.isEmpty()) return List.of();
        List<CitationView> saved = new ArrayList<>();
        Timestamp now = Timestamp.from(clock.instant());
        for (RankedHit h : hits) {
            String cid = "cit_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            db.update("""
                    INSERT INTO agent_turn_citation (
                        citation_id, turn_id, tenant_id, owner_id, kb_id, doc_id, chunk_id,
                        doc_title, doc_version, location_label, heading_path, snippet, score, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, cid, turnId, account.tenant(), account.name(), h.kbId(), h.docId(), h.chunkId(),
                    truncate(h.docTitle(), 190), h.docVersion(),
                    truncate(h.locationLabel(), 120), truncate(h.headingPath(), 250),
                    h.snippet(), h.hybridScore(), now);
            saved.add(new CitationView(cid, h.kbId(), h.docId(), h.chunkId(), h.docTitle(),
                    h.docVersion(), h.locationLabel(), h.headingPath(), h.snippet(), h.hybridScore()));
        }
        return saved;
    }

    List<CitationView> listTurnCitations(AgentSettings.Account account, String turnId) {
        return db.query("""
                SELECT citation_id, kb_id, doc_id, chunk_id, doc_title, doc_version,
                       location_label, heading_path, snippet, score
                FROM agent_turn_citation
                WHERE turn_id = ? AND tenant_id = ? AND owner_id = ?
                ORDER BY score DESC
                """, (rs, i) -> new CitationView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getInt(6), rs.getString(7), rs.getString(8),
                rs.getString(9), rs.getDouble(10)
        ), turnId, account.tenant(), account.name());
    }

    // ==================== 文件中心：上传、预览、表格画像、鉴权下载、删除 ====================

    UploadedFileDetail uploadFile(AgentSettings.Account account, String rawFileName, byte[] bytes,
                                  String projectId, String kbId, boolean indexToKb) {
        long start = System.currentTimeMillis();
        IngestedDocument parsed = ingestion.ingest(rawFileName, bytes);
        String fileId = "fil_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path userDir = userStorageDir(account, "uploads");
        String diskName = fileId + "." + parsed.ext();
        Path target = DocumentIngestionEngine.resolveSafePath(userDir, diskName);
        try {
            Files.createDirectories(userDir);
            Files.write(target, bytes);
        } catch (IOException ex) {
            throw new IllegalStateException("文件存储失败", ex);
        }

        String kbDocId = null;
        if (indexToKb) {
            KnowledgeDocView doc = ingestDocument(account, kbId, null, parsed.cleanFileName(), bytes, fileId);
            kbDocId = doc.docId();
        }

        TabularProfile tabular = parsed.tabular();
        String schemaJson = tabular == null ? null : writeJson(tabular.schema());
        String statsJson = tabular == null ? null : writeJson(Map.of(
                "sheetName", tabular.sheetName(),
                "totalRows", tabular.totalRows(),
                "columnCount", tabular.columns().size()
        ));
        String previewJson = tabular == null ? writeJson(parsed.chunks().stream().limit(5).toList()) : writeJson(tabular);
        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO agent_uploaded_file (
                    file_id, tenant_id, owner_id, project_id, file_name, file_ext, mime_type,
                    size_bytes, content_sha256, storage_path, tabular, schema_json, stats_json,
                    preview_json, kb_doc_id, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'READY', ?)
                """,
                fileId, account.tenant(), account.name(),
                (projectId == null || projectId.isBlank()) ? "general" : projectId.trim(),
                parsed.cleanFileName(), parsed.ext(), parsed.mimeType(), parsed.sizeBytes(),
                parsed.sha256(), target.toString(), tabular != null,
                schemaJson, statsJson, previewJson, kbDocId, now);

        toolRegistry.recordAudit(account, null, "builtin.file.read", SourceType.BUILTIN, RiskLevel.L1,
                "COMPLETED", System.currentTimeMillis() - start,
                "upload=" + parsed.cleanFileName() + ", tabular=" + (tabular != null));
        return getUploadedFileDetail(account, fileId);
    }

    List<UploadedFileView> listUploadedFiles(AgentSettings.Account account) {
        return db.query("""
                SELECT file_id, project_id, file_name, file_ext, mime_type, size_bytes,
                       content_sha256, tabular, kb_doc_id, status, created_at
                FROM agent_uploaded_file
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC
                """, (rs, i) -> new UploadedFileView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getBoolean(8),
                rs.getString(9), rs.getString(10), rs.getTimestamp(11).toInstant()
        ), account.tenant(), account.name());
    }

    UploadedFileDetail getUploadedFileDetail(AgentSettings.Account account, String fileId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT file_id, project_id, file_name, file_ext, mime_type, size_bytes,
                       content_sha256, tabular, kb_doc_id, status, created_at, preview_json
                FROM agent_uploaded_file
                WHERE file_id = ? AND tenant_id = ? AND owner_id = ?
                """, fileId, account.tenant(), account.name());
        if (rows.isEmpty()) throw new NoSuchElementException("未找到文件：" + fileId);
        Map<String, Object> r = rows.get(0);
        boolean isTabular = Boolean.TRUE.equals(r.get("TABULAR"));
        UploadedFileView view = new UploadedFileView(
                (String) r.get("FILE_ID"), (String) r.get("PROJECT_ID"),
                (String) r.get("FILE_NAME"), (String) r.get("FILE_EXT"),
                (String) r.get("MIME_TYPE"), ((Number) r.get("SIZE_BYTES")).longValue(),
                (String) r.get("CONTENT_SHA256"), isTabular,
                (String) r.get("KB_DOC_ID"), (String) r.get("STATUS"),
                ((Timestamp) r.get("CREATED_AT")).toInstant()
        );
        String previewRaw = (String) r.get("PREVIEW_JSON");
        TabularProfile tabular = null;
        List<ChunkView> chunks = List.of();
        if (isTabular && previewRaw != null) {
            try {
                tabular = json.readValue(previewRaw, TabularProfile.class);
            } catch (Exception ignored) {}
        } else if (view.kbDocId() != null) {
            try {
                chunks = getDocDetail(account, view.kbDocId()).chunks();
            } catch (Exception ignored) {}
        } else if (previewRaw != null) {
            try {
                List<ParsedChunk> pcs = json.readValue(previewRaw, new TypeReference<List<ParsedChunk>>() {});
                chunks = pcs.stream().map(c -> new ChunkView("preview-" + c.index(), c.index(),
                        c.headingPath(), c.locationLabel(), c.content(), c.content().length())).toList();
            } catch (Exception ignored) {}
        }
        return new UploadedFileDetail(view, tabular, chunks);
    }

    BinaryPayload downloadUploadedFile(AgentSettings.Account account, String fileId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT file_name, mime_type, storage_path FROM agent_uploaded_file
                WHERE file_id = ? AND tenant_id = ? AND owner_id = ?
                """, fileId, account.tenant(), account.name());
        if (rows.isEmpty()) throw new NoSuchElementException("未找到文件：" + fileId);
        Map<String, Object> r = rows.get(0);
        Path base = userStorageDir(account, "uploads");
        Path stored = Path.of((String) r.get("STORAGE_PATH")).toAbsolutePath().normalize();
        if (!stored.startsWith(base.toAbsolutePath().normalize()) || !Files.exists(stored)) {
            throw new NoSuchElementException("文件实体不存在");
        }
        try {
            return new BinaryPayload((String) r.get("FILE_NAME"), (String) r.get("MIME_TYPE"), Files.readAllBytes(stored));
        } catch (IOException ex) {
            throw new IllegalStateException("读取文件失败", ex);
        }
    }

    void deleteUploadedFile(AgentSettings.Account account, String fileId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT storage_path FROM agent_uploaded_file
                WHERE file_id = ? AND tenant_id = ? AND owner_id = ?
                """, fileId, account.tenant(), account.name());
        if (rows.isEmpty()) throw new NoSuchElementException("未找到文件：" + fileId);
        Path stored = Path.of((String) rows.get(0).get("STORAGE_PATH")).toAbsolutePath().normalize();
        Path base = userStorageDir(account, "uploads").toAbsolutePath().normalize();
        if (stored.startsWith(base)) {
            try { Files.deleteIfExists(stored); } catch (IOException ignored) {}
        }
        db.update("DELETE FROM agent_uploaded_file WHERE file_id = ? AND tenant_id = ? AND owner_id = ?",
                fileId, account.tenant(), account.name());
    }

    /**
     * 为对话轮次读取已附加文件的结构化统计或文本摘录，并构建可追溯引用。
     */
    record AttachedFileContext(String textContext, List<RankedHit> pseudoCitations) {}

    AttachedFileContext readAttachedFiles(AgentSettings.Account account, List<String> fileIds) {
        if (fileIds == null || fileIds.isEmpty()) return new AttachedFileContext("", List.of());
        StringBuilder sb = new StringBuilder();
        List<RankedHit> cites = new ArrayList<>();
        for (String fid : fileIds.stream().filter(Objects::nonNull).distinct().limit(5).toList()) {
            UploadedFileDetail detail = getUploadedFileDetail(account, fid);
            UploadedFileView f = detail.file();
            sb.append("【附件：").append(f.fileName()).append("】\n");
            if (detail.tabular() != null) {
                TabularProfile tp = detail.tabular();
                sb.append("表格 ").append(tp.sheetName()).append("：共 ").append(tp.totalRows())
                        .append(" 行，").append(tp.columns().size()).append(" 列（")
                        .append(String.join("、", tp.columns())).append("）。\n");
                for (ColumnProfile col : tp.schema()) {
                    if ("NUMBER".equals(col.inferredType())) {
                        sb.append("- ").append(col.name()).append("：有效 ").append(col.nonNullCount())
                                .append(" 项，合计 ").append(col.sum())
                                .append("，均值 ").append(col.avg())
                                .append("，最小 ").append(col.min())
                                .append("，最大 ").append(col.max()).append("\n");
                    }
                }
                cites.add(new RankedHit("attached", "对话附件", "PERSONAL", f.fileId(), f.fileName(), 1,
                        f.fileId() + "-schema", tp.sheetName(), tp.sheetName() + " Rows 1-" + tp.totalRows(),
                        "共 " + tp.totalRows() + " 行 × " + tp.columns().size() + " 列：" + String.join("、", tp.columns()),
                        1.0, 1.0, 1.0));
            } else if (!detail.excerptChunks().isEmpty()) {
                for (ChunkView cv : detail.excerptChunks().stream().limit(3).toList()) {
                    sb.append("[").append(cv.locationLabel()).append("] ").append(cv.content()).append("\n");
                    cites.add(new RankedHit("attached", "对话附件", "PERSONAL", f.fileId(), f.fileName(), 1,
                            cv.chunkId(), cv.headingPath(), cv.locationLabel(),
                            truncate(cv.content().replaceAll("\\s+", " "), 200),
                            1.0, 1.0, 1.0));
                }
            }
        }
        return new AttachedFileContext(sb.toString().trim(), cites);
    }

    // ==================== 成果文件生成、列表、下载与删除 ====================

    ArtifactFileView exportReportArtifact(AgentSettings.Account account, String sourceRunId,
                                          String formatRaw, StructuredReport report, String fallbackTitle) {
        long start = System.currentTimeMillis();
        String fmt = formatRaw == null ? "md" : formatRaw.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("md", "csv", "xlsx").contains(fmt)) {
            throw new IllegalArgumentException("仅支持导出 md / csv / xlsx 格式");
        }
        if (report == null) {
            throw new IllegalArgumentException("当前轮次没有可导出的分析成果");
        }

        String baseTitle = (fallbackTitle == null || fallbackTitle.isBlank() ? "分析成果" : fallbackTitle)
                .replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (baseTitle.length() > 36) baseTitle = baseTitle.substring(0, 36);
        String artifactId = "art_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String fileName = baseTitle + "_" + artifactId.substring(4, 10) + "." + fmt;

        byte[] content;
        String mime;
        if ("md".equals(fmt)) {
            mime = "text/markdown; charset=utf-8";
            content = renderMarkdownReport(report).getBytes(StandardCharsets.UTF_8);
        } else if ("csv".equals(fmt)) {
            mime = "text/csv; charset=utf-8";
            content = ("\uFEFF" + renderCsvReport(report)).getBytes(StandardCharsets.UTF_8);
        } else {
            mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            content = renderXlsxReport(report);
        }

        Path dir = userStorageDir(account, "artifacts");
        Path target = DocumentIngestionEngine.resolveSafePath(dir, artifactId + "." + fmt);
        try {
            Files.createDirectories(dir);
            Files.write(target, content);
        } catch (IOException ex) {
            throw new IllegalStateException("写入成果文件失败", ex);
        }

        String summary = truncate(Objects.toString(report.executiveSummary(), fallbackTitle), 240);
        Timestamp now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO agent_artifact_file (
                    artifact_id, tenant_id, owner_id, source_run_id, file_name, format,
                    mime_type, size_bytes, storage_path, summary, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, artifactId, account.tenant(), account.name(), sourceRunId,
                fileName, fmt, mime, content.length, target.toString(), summary, now);

        toolRegistry.recordAudit(account, sourceRunId, "builtin.file.export", SourceType.BUILTIN, RiskLevel.L1,
                "COMPLETED", System.currentTimeMillis() - start,
                "artifact=" + fileName + ", format=" + fmt + ", bytes=" + content.length);
        return new ArtifactFileView(artifactId, sourceRunId, fileName, fmt, mime, content.length, summary, now.toInstant());
    }

    List<ArtifactFileView> listArtifacts(AgentSettings.Account account) {
        return db.query("""
                SELECT artifact_id, source_run_id, file_name, format, mime_type, size_bytes, summary, created_at
                FROM agent_artifact_file
                WHERE tenant_id = ? AND owner_id = ?
                ORDER BY created_at DESC
                """, (rs, i) -> new ArtifactFileView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getTimestamp(8).toInstant()
        ), account.tenant(), account.name());
    }

    BinaryPayload downloadArtifact(AgentSettings.Account account, String artifactId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT file_name, mime_type, storage_path FROM agent_artifact_file
                WHERE artifact_id = ? AND tenant_id = ? AND owner_id = ?
                """, artifactId, account.tenant(), account.name());
        if (rows.isEmpty()) throw new NoSuchElementException("未找到成果文件：" + artifactId);
        Map<String, Object> r = rows.get(0);
        Path base = userStorageDir(account, "artifacts").toAbsolutePath().normalize();
        Path stored = Path.of((String) r.get("STORAGE_PATH")).toAbsolutePath().normalize();
        if (!stored.startsWith(base) || !Files.exists(stored)) {
            throw new NoSuchElementException("成果文件不存在");
        }
        try {
            return new BinaryPayload((String) r.get("FILE_NAME"), (String) r.get("MIME_TYPE"), Files.readAllBytes(stored));
        } catch (IOException ex) {
            throw new IllegalStateException("读取成果文件失败", ex);
        }
    }

    void deleteArtifact(AgentSettings.Account account, String artifactId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT storage_path FROM agent_artifact_file
                WHERE artifact_id = ? AND tenant_id = ? AND owner_id = ?
                """, artifactId, account.tenant(), account.name());
        if (rows.isEmpty()) throw new NoSuchElementException("未找到成果文件：" + artifactId);
        Path stored = Path.of((String) rows.get(0).get("STORAGE_PATH")).toAbsolutePath().normalize();
        Path base = userStorageDir(account, "artifacts").toAbsolutePath().normalize();
        if (stored.startsWith(base)) {
            try { Files.deleteIfExists(stored); } catch (IOException ignored) {}
        }
        db.update("DELETE FROM agent_artifact_file WHERE artifact_id = ? AND tenant_id = ? AND owner_id = ?",
                artifactId, account.tenant(), account.name());
    }

    // ==================== 报告渲染与内部辅助 ====================

    private static String renderMarkdownReport(StructuredReport r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(Objects.toString(r.question(), "分析报告")).append("\n\n");
        if (r.executiveSummary() != null && !r.executiveSummary().isBlank()) {
            sb.append("## 核心结论\n\n").append(r.executiveSummary()).append("\n\n");
        }
        if (r.conclusions() != null && !r.conclusions().isEmpty()) {
            sb.append("## 详细发现\n\n");
            for (var c : r.conclusions()) {
                sb.append("- ").append(c.statement()).append("\n");
            }
            sb.append("\n");
        }
        if (r.evidenceCards() != null && !r.evidenceCards().isEmpty()) {
            sb.append("## 证据明细\n\n");
            for (var card : r.evidenceCards()) {
                sb.append("### ").append(card.title()).append("\n\n");
                sb.append("| ").append(String.join(" | ", card.columns())).append(" |\n");
                sb.append("| ").append(String.join(" | ", Collections.nCopies(card.columns().size(), "---"))).append(" |\n");
                for (var row : card.rows()) {
                    sb.append("| ").append(row.stream().map(v -> v == null ? "" : String.valueOf(v).replace("|", "\\|"))
                            .collect(java.util.stream.Collectors.joining(" | "))).append(" |\n");
                }
                sb.append("\n");
            }
        }
        if (r.recommendations() != null && !r.recommendations().isEmpty()) {
            sb.append("## 行动建议\n\n");
            for (String rec : r.recommendations()) sb.append("- ").append(rec).append("\n");
        }
        return sb.toString();
    }

    private static String renderCsvReport(StructuredReport r) {
        if (r.evidenceCards() != null && !r.evidenceCards().isEmpty()) {
            var card = r.evidenceCards().get(0);
            StringBuilder sb = new StringBuilder();
            sb.append(csvLine(new ArrayList<>(card.columns()))).append("\r\n");
            for (var row : card.rows()) sb.append(csvLine(row)).append("\r\n");
            return sb.toString();
        }
        return csvLine(List.of("问题", "摘要")) + "\r\n"
                + csvLine(List.of(Objects.toString(r.question(), ""), Objects.toString(r.executiveSummary(), ""))) + "\r\n";
    }

    private static byte[] renderXlsxReport(StructuredReport r) {
        if (r.evidenceCards() != null && !r.evidenceCards().isEmpty()) {
            var card = r.evidenceCards().get(0);
            return DocumentIngestionEngine.writeXlsx(card.title(), card.columns(), card.rows());
        }
        return DocumentIngestionEngine.writeXlsx(
                "摘要",
                List.of("项目", "内容"),
                List.of(
                        List.of("问题", Objects.toString(r.question(), "")),
                        List.of("结论摘要", Objects.toString(r.executiveSummary(), ""))
                ));
    }

    private static String csvLine(List<?> cells) {
        List<String> out = new ArrayList<>(cells.size());
        for (Object v : cells) {
            String raw = v == null ? "" : String.valueOf(v);
            if (!raw.isEmpty() && "=+-@".indexOf(raw.charAt(0)) >= 0) raw = "'" + raw;
            out.add("\"" + raw.replace("\"", "\"\"") + "\"");
        }
        return String.join(",", out);
    }

    private boolean canReadBase(AgentSettings.Account account, KnowledgeBaseView kb) {
        if (Scope.ORG.name().equals(kb.scope())) return true;
        if (Scope.PERSONAL.name().equals(kb.scope())) return kb.owned();
        if (Scope.PROJECT.name().equals(kb.scope())) {
            return kb.owned() || (kb.projectId() != null
                    && dataSources.canAccessDomain(account.tenant(), account.name(), kb.projectId()));
        }
        return false;
    }

    private KnowledgeBaseView getReadableBase(AgentSettings.Account account, String kbId) {
        return listVisibleBases(account).stream()
                .filter(b -> b.kbId().equals(kbId))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("未找到知识库或无权访问：" + kbId));
    }

    private List<KnowledgeDocView> queryDocsBySql(String sql, AgentSettings.Account account, Object... args) {
        return db.query(sql, (rs, i) -> new KnowledgeDocView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getLong(8),
                rs.getInt(9), rs.getString(10), rs.getString(11), rs.getInt(12),
                readMetaMap(rs.getString(13)), rs.getString(14),
                account.name().equals(rs.getString(15)),
                rs.getTimestamp(16).toInstant(), rs.getTimestamp(17).toInstant()
        ), args);
    }

    private void refreshBaseStats(String kbId, String tenantId) {
        Integer docs = db.queryForObject(
                "SELECT COUNT(*) FROM agent_knowledge_doc WHERE kb_id = ? AND tenant_id = ?",
                Integer.class, kbId, tenantId);
        Integer chunks = db.queryForObject(
                "SELECT COUNT(*) FROM agent_knowledge_chunk WHERE kb_id = ? AND tenant_id = ?",
                Integer.class, kbId, tenantId);
        db.update("UPDATE agent_knowledge_base SET doc_count = ?, chunk_count = ?, updated_at = ? WHERE kb_id = ? AND tenant_id = ?",
                docs == null ? 0 : docs, chunks == null ? 0 : chunks, Timestamp.from(clock.instant()), kbId, tenantId);
    }

    private Path userStorageDir(AgentSettings.Account account, String bucket) {
        return settings.directory().resolve("var").resolve("files")
                .resolve(account.tenant()).resolve(account.name()).resolve(bucket)
                .toAbsolutePath().normalize();
    }

    private static Scope parseScope(String raw) {
        if (raw == null || raw.isBlank()) return Scope.PERSONAL;
        try {
            return Scope.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的知识库作用域：" + raw + "（仅支持 PERSONAL/PROJECT/ORG）");
        }
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private Map<String, Object> readMetaMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try { return json.readValue(raw, new TypeReference<Map<String, Object>>() {}); }
        catch (Exception ex) { return Map.of(); }
    }

    private Map<String, Integer> readTermMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try { return json.readValue(raw, new TypeReference<Map<String, Integer>>() {}); }
        catch (Exception ex) { return Map.of(); }
    }

    private double[] readVector(String raw) {
        if (raw == null || raw.isBlank()) return new double[HybridRetrievalService.LOCAL_VECTOR_DIM];
        try { return json.readValue(raw, double[].class); }
        catch (Exception ex) { return new double[HybridRetrievalService.LOCAL_VECTOR_DIM]; }
    }

    private String writeJson(Object obj) {
        try { return json.writeValueAsString(obj); }
        catch (Exception ex) { throw new IllegalStateException("JSON 序列化失败", ex); }
    }
}
