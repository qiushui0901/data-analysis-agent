package io.dataanaagent.app;

import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.runtime.coordinator.AgentRuntime;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * v0.8 知识库与文件中心统一 REST API（严格走现有 Basic 鉴权与租户/所有者隔离）。
 */
@RestController
class KnowledgeFileController {

    private final Access access;
    private final KnowledgeFileService service;
    private final Assistant assistant;
    private final AgentRuntime runtime;
    private final DataSourceService dataSources;

    KnowledgeFileController(Access access, KnowledgeFileService service, Assistant assistant,
                            AgentRuntime runtime, DataSourceService dataSources) {
        this.access = access;
        this.service = service;
        this.assistant = assistant;
        this.runtime = runtime;
        this.dataSources = dataSources;
    }

    record CreateKbRequest(String name, String scope, String projectId, String description) {}
    record CreateTextDocRequest(String title, String fileName, String content) {}
    record SearchRequest(String query, String domainId, String kbId, Integer topK) {}
    record ExportArtifactRequest(String runId, String format) {}
    record FilesOverview(List<KnowledgeFileService.UploadedFileView> uploaded,
                         List<KnowledgeFileService.ArtifactFileView> artifacts) {}

    // ==================== 知识库 API ====================

    @GetMapping("/api/knowledge/bases")
    List<KnowledgeFileService.KnowledgeBaseView> listBases(Principal principal) {
        return service.listVisibleBases(access.account(principal.getName()));
    }

    @PostMapping(path = "/api/knowledge/bases", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeFileService.KnowledgeBaseView createBase(Principal principal, @RequestBody CreateKbRequest req) {
        if (req == null) throw new IllegalArgumentException("请求体不能为空");
        return service.createBase(access.account(principal.getName()), req.name(), req.scope(), req.projectId(), req.description());
    }

    @DeleteMapping("/api/knowledge/bases/{kbId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteBase(Principal principal, @PathVariable("kbId") String kbId) {
        service.deleteBase(access.account(principal.getName()), kbId);
    }

    @GetMapping("/api/knowledge/docs")
    List<KnowledgeFileService.KnowledgeDocView> listAllDocs(Principal principal,
                                                            @RequestParam(value = "kbId", required = false) String kbId) {
        return service.listDocs(access.account(principal.getName()), kbId);
    }

    @GetMapping("/api/knowledge/bases/{kbId}/docs")
    List<KnowledgeFileService.KnowledgeDocView> listDocsByKb(Principal principal, @PathVariable("kbId") String kbId) {
        return service.listDocs(access.account(principal.getName()), kbId);
    }

    @PostMapping(path = "/api/knowledge/bases/{kbId}/docs", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeFileService.KnowledgeDocView createTextDoc(Principal principal,
                                                        @PathVariable("kbId") String kbId,
                                                        @RequestBody CreateTextDocRequest req) {
        if (req == null || req.content() == null || req.content().isBlank()) {
            throw new IllegalArgumentException("文档内容不能为空");
        }
        String fileName = (req.fileName() == null || req.fileName().isBlank())
                ? ((req.title() == null || req.title().isBlank() ? "document" : req.title().trim().replaceAll("[\\\\/]", "_")) + ".md")
                : req.fileName().trim();
        return service.ingestDocument(access.account(principal.getName()), kbId, req.title(),
                fileName, req.content().getBytes(StandardCharsets.UTF_8), null);
    }

    @PostMapping(path = "/api/knowledge/bases/{kbId}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeFileService.KnowledgeDocView uploadDoc(Principal principal,
                                                    @PathVariable("kbId") String kbId,
                                                    @RequestParam("file") MultipartFile file,
                                                    @RequestParam(value = "title", required = false) String title) throws IOException {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择要上传的文档");
        return service.ingestDocument(access.account(principal.getName()), kbId, title,
                file.getOriginalFilename(), file.getBytes(), null);
    }

    @GetMapping("/api/knowledge/docs/{docId}")
    KnowledgeFileService.KnowledgeDocDetail docDetail(Principal principal, @PathVariable("docId") String docId) {
        return service.getDocDetail(access.account(principal.getName()), docId);
    }

    @DeleteMapping("/api/knowledge/docs/{docId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteDoc(Principal principal, @PathVariable("docId") String docId) {
        service.deleteDoc(access.account(principal.getName()), docId);
    }

    @PostMapping(path = "/api/knowledge/search", consumes = MediaType.APPLICATION_JSON_VALUE)
    List<HybridRetrievalService.RankedHit> search(Principal principal, @RequestBody SearchRequest req) {
        if (req == null || req.query() == null || req.query().isBlank()) {
            throw new IllegalArgumentException("检索词不能为空");
        }
        int topK = req.topK() == null ? 6 : req.topK();
        return service.search(access.account(principal.getName()), req.query().trim(), req.domainId(), req.kbId(), topK);
    }

    // ==================== 文件中心与成果导出 API ====================

    @GetMapping("/api/files")
    FilesOverview listFiles(Principal principal) {
        var account = access.account(principal.getName());
        return new FilesOverview(service.listUploadedFiles(account), service.listArtifacts(account));
    }

    @PostMapping(path = "/api/files/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeFileService.UploadedFileDetail uploadFile(
            Principal principal,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "projectId", required = false) String projectId,
            @RequestParam(value = "kbId", required = false) String kbId,
            @RequestParam(value = "indexToKb", defaultValue = "true") boolean indexToKb) throws IOException {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择要上传的文件");
        return service.uploadFile(access.account(principal.getName()), file.getOriginalFilename(),
                file.getBytes(), projectId, kbId, indexToKb);
    }

    @GetMapping("/api/files/uploaded/{fileId}")
    KnowledgeFileService.UploadedFileDetail uploadedDetail(Principal principal, @PathVariable("fileId") String fileId) {
        return service.getUploadedFileDetail(access.account(principal.getName()), fileId);
    }

    @GetMapping("/api/files/uploaded/{fileId}/download")
    ResponseEntity<byte[]> downloadUploaded(Principal principal, @PathVariable("fileId") String fileId) {
        var payload = service.downloadUploadedFile(access.account(principal.getName()), fileId);
        return binaryResponse(payload);
    }

    @DeleteMapping("/api/files/uploaded/{fileId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteUploaded(Principal principal, @PathVariable("fileId") String fileId) {
        service.deleteUploadedFile(access.account(principal.getName()), fileId);
    }

    @PostMapping(path = "/api/files/artifacts/export", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeFileService.ArtifactFileView exportArtifact(Principal principal, @RequestBody ExportArtifactRequest req) {
        if (req == null || req.runId() == null || req.runId().isBlank()) {
            throw new IllegalArgumentException("请指定需要导出的轮次或任务 ID");
        }
        var account = access.account(principal.getName());
        StructuredReport report;
        String title;
        if (req.runId().startsWith("t-")) {
            var turn = assistant.owned(account, req.runId());
            report = turn.report;
            title = turn.goal;
        } else {
            var run = runtime.findRun(req.runId())
                    .filter(r -> account.tenant().equals(r.tenantId()) && account.name().equals(r.ownerId())
                            && dataSources.canAccessDomain(account.tenant(), account.name(), r.domainId()))
                    .orElseThrow(() -> new NoSuchElementException("未找到分析任务：" + req.runId()));
            report = runtime.extractReport(run);
            title = run.goal();
        }
        return service.exportReportArtifact(account, req.runId(), req.format(), report, title);
    }

    @GetMapping("/api/files/artifacts/{artifactId}/download")
    ResponseEntity<byte[]> downloadArtifact(Principal principal, @PathVariable("artifactId") String artifactId) {
        var payload = service.downloadArtifact(access.account(principal.getName()), artifactId);
        return binaryResponse(payload);
    }

    @DeleteMapping("/api/files/artifacts/{artifactId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteArtifact(Principal principal, @PathVariable("artifactId") String artifactId) {
        service.deleteArtifact(access.account(principal.getName()), artifactId);
    }

    private static ResponseEntity<byte[]> binaryResponse(KnowledgeFileService.BinaryPayload payload) {
        String encoded = URLEncoder.encode(payload.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, payload.mimeType())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff")
                .body(payload.bytes());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> handleNotFound(NoSuchElementException ex) {
        return Map.of("error", ex.getMessage() == null ? "资源不存在" : ex.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> handleBadRequest(IllegalArgumentException ex) {
        return Map.of("error", ex.getMessage() == null ? "请求参数错误" : ex.getMessage());
    }

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    Map<String, String> handleForbidden(SecurityException ex) {
        return Map.of("error", ex.getMessage() == null ? "无权访问" : ex.getMessage());
    }
}
