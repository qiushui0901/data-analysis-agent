package io.dataanaagent.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * v0.8 企业知识与文件全面测试：
 * - 多格式解析与分块（Markdown/TXT/CSV/JSON/HTML/XLSX/DOCX/PDF）；
 * - 安全校验（路径穿越、扩展名白名单、魔数校验、ZIP 炸弹、XXE 防护、HTML 脚本清除、Excel 公式注入防护）；
 * - BM25 + 语义向量混合检索与多租户/作用域严格隔离；
 * - Agent SEARCH_KNOWLEDGE 引用溯源、附件表格解读与成果文件（MD/CSV/XLSX）鉴权导出下载。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"agent.root=..", "agent.workers=2", "agent.model=mock",
                "spring.datasource.url=jdbc:h2:mem:testv08;DB_CLOSE_ON_EXIT=FALSE"})
class KnowledgeFilesV08Test {

    static final String PASSWORD = UUID.randomUUID().toString();
    static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("agent.accounts[0].name", () -> "alice");
        registry.add("agent.accounts[0].tenant", () -> "tenant-a");
        registry.add("agent.accounts[0].password", () -> PASSWORD);
        registry.add("agent.accounts[1].name", () -> "ally");
        registry.add("agent.accounts[1].tenant", () -> "tenant-a");
        registry.add("agent.accounts[1].password", () -> PASSWORD);
        registry.add("agent.accounts[2].name", () -> "bob");
        registry.add("agent.accounts[2].tenant", () -> "tenant-b");
        registry.add("agent.accounts[2].password", () -> PASSWORD);
    }

    @Autowired DocumentIngestionEngine ingestion;
    @Autowired TestRestTemplate client;

    private TestRestTemplate as(String user) {
        return client.withBasicAuth(user, PASSWORD);
    }

    private ResponseEntity<JsonNode> postJson(TestRestTemplate api, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return api.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> uploadMultipart(TestRestTemplate api, String path,
                                                     String fileName, byte[] content,
                                                     Map<String, String> extraFields) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new ByteArrayResource(content) {
            @Override public String getFilename() { return fileName; }
        });
        if (extraFields != null) {
            extraFields.forEach(body::add);
        }
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.MULTIPART_FORM_DATA);
        return api.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    @Test
    void parsesAllSupportedFormatsAndPreservesLocations() throws Exception {
        // 1. Markdown 章节树与行号
        var md = ingestion.ingest("guide.md",
                "# 费用制度\n\n## 差旅报销\n住宿上限 600 元/晚。\n\n## 审批时效\n主管需在 48 小时内审批。".getBytes(StandardCharsets.UTF_8));
        assertThat(md.chunks()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(md.chunks().stream().map(DocumentIngestionEngine.ParsedChunk::headingPath))
                .anyMatch(h -> h.contains("费用制度 > 差旅报销"));

        // 2. HTML 脚本与事件净化
        var html = ingestion.ingest("notice.html",
                "<html><body><h1>安全公告</h1><script>alert('xss')</script><p>禁止明文传输密钥。</p></body></html>".getBytes(StandardCharsets.UTF_8));
        assertThat(html.chunks().get(0).content()).contains("禁止明文传输密钥").doesNotContain("alert('xss')");

        // 3. CSV 表格 Schema 与数值统计
        var csv = ingestion.ingest("sales.csv",
                "region,amount,orders\nAPAC,1000,10\nEU,500,5\nNA,1500,15\n".getBytes(StandardCharsets.UTF_8));
        assertThat(csv.tabular()).isNotNull();
        assertThat(csv.tabular().totalRows()).isEqualTo(3);
        var amountCol = csv.tabular().schema().stream().filter(c -> c.name().equals("amount")).findFirst().orElseThrow();
        assertThat(amountCol.inferredType()).isEqualTo("NUMBER");
        assertThat(amountCol.sum()).isEqualTo(3000.0);
        assertThat(amountCol.avg()).isEqualTo(1000.0);

        // 4. JSON 数组表格识别
        var jsonDoc = ingestion.ingest("kpi.json",
                "[{\"metric\":\"GMV\",\"val\":200},{\"metric\":\"MRR\",\"val\":80}]".getBytes(StandardCharsets.UTF_8));
        assertThat(jsonDoc.tabular()).isNotNull();
        assertThat(jsonDoc.tabular().totalRows()).isEqualTo(2);

        // 5. 标准 XLSX 往返生成与解析（含公式注入防护）
        byte[] xlsxBytes = DocumentIngestionEngine.writeXlsx(
                "季度汇总",
                List.of("区域", "营收", "备注"),
                List.of(
                        List.of("华东", 1200, "=CMD|' /C calc'!A0"),
                        List.of("华北", 800, "正常")
                ));
        var xlsx = ingestion.ingest("report.xlsx", xlsxBytes);
        assertThat(xlsx.tabular()).isNotNull();
        assertThat(xlsx.tabular().sheetName()).isEqualTo("季度汇总");
        assertThat(xlsx.tabular().totalRows()).isEqualTo(2);
        assertThat(xlsx.tabular().previewRows().get(0).get(2)).startsWith("'=");
        assertThat(xlsx.chunks().get(0).locationLabel()).contains("Sheet:季度汇总");

        // 6. 标准 DOCX 解析
        byte[] docxBytes = buildSimpleDocx("产品规范", "所有导出接口必须经过服务端鉴权校验。");
        var docx = ingestion.ingest("spec.docx", docxBytes);
        assertThat(docx.chunks()).isNotEmpty();
        assertThat(docx.chunks().stream().map(DocumentIngestionEngine.ParsedChunk::content).reduce("", String::concat))
                .contains("服务端鉴权校验");

        // 7. 基础 PDF 文本流解析
        byte[] pdfBytes = buildSimplePdf("Quarterly Revenue Summary 2026");
        var pdf = ingestion.ingest("summary.pdf", pdfBytes);
        assertThat(pdf.chunks()).isNotEmpty();
        assertThat(pdf.chunks().get(0).locationLabel()).isEqualTo("Page 1");
        assertThat(pdf.chunks().get(0).content()).contains("Quarterly Revenue Summary 2026");
    }

    @Test
    void rejectsUnsafeUploadsPathTraversalZipBombAndXxe() throws Exception {
        // 路径穿越
        assertThatThrownBy(() -> ingestion.ingest("../secret.md", "hi".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("路径");
        // 非法扩展名
        assertThatThrownBy(() -> ingestion.ingest("run.sh", "rm -rf /".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不支持的文件类型");
        // 伪造魔数（非 ZIP 冒充 xlsx）
        assertThatThrownBy(() -> ingestion.ingest("fake.xlsx", "not-a-zip".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("OOXML");
        // 伪造 PDF
        assertThatThrownBy(() -> ingestion.ingest("fake.pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("PDF");
        // 文本夹带 NUL 字节
        assertThatThrownBy(() -> ingestion.ingest("bin.txt", new byte[]{'a', 0, 'b'}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("二进制");
        // XXE 攻击拦截
        byte[] xxeDocx = buildZipWithSingleXml("word/document.xml",
                "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body></w:document>");
        assertThatThrownBy(() -> ingestion.ingest("xxe.docx", xxeDocx))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("XXE");
        // ZIP 炸弹（高压缩比大量零字节）
        byte[] zipBomb = buildZipWithSingleXml("xl/worksheets/sheet1.xml", "A".repeat(400_000));
        assertThatThrownBy(() -> ingestion.ingest("bomb.xlsx", zipBomb))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ZIP 炸弹");
    }

    @Test
    void endToEndKnowledgeIsolationCitationsAttachedFilesAndArtifactExport() {
        var alice = as("alice");
        var ally = as("ally");
        var bob = as("bob");

        // 1. 获取默认个人库与企业公共库
        JsonNode bases = alice.getForObject("/api/knowledge/bases", JsonNode.class);
        assertThat(bases.size()).isGreaterThanOrEqualTo(2);
        String personalKbId = null;
        String orgKbId = null;
        for (JsonNode b : bases) {
            if ("PERSONAL".equals(b.path("scope").asText())) personalKbId = b.path("kbId").asText();
            if ("ORG".equals(b.path("scope").asText())) orgKbId = b.path("kbId").asText();
        }
        assertThat(personalKbId).isNotBlank();
        assertThat(orgKbId).isNotBlank();

        // 2. alice 上传个人文档 + 企业公共文档（并测试同文件名版本递增 v1 -> v2）
        var pDoc = postJson(alice, "/api/knowledge/bases/" + personalKbId + "/docs", Map.of(
                "title", "个人备忘录",
                "fileName", "private-note.md",
                "content", "# 个人目标\n机密暗号 ALPHA-9988 仅个人可见。"
        ));
        assertThat(pDoc.getStatusCode().value()).isEqualTo(201);

        var oDocV1 = postJson(alice, "/api/knowledge/bases/" + orgKbId + "/docs", Map.of(
                "title", "企业报销审批规范",
                "fileName", "expense-policy.md",
                "content", "# 报销制度\n## 审批规则\n单笔 5000 元以内由部门经理在 24 小时内审批。"
        ));
        assertThat(oDocV1.getStatusCode().value()).isEqualTo(201);
        assertThat(oDocV1.getBody().path("versionNo").asInt()).isEqualTo(1);

        var oDocV2 = postJson(alice, "/api/knowledge/bases/" + orgKbId + "/docs", Map.of(
                "title", "企业报销审批规范",
                "fileName", "expense-policy.md",
                "content", "# 报销制度\n## 审批规则\n单笔 5000 元以内由部门经理在 24 小时内审批，超额需财务复核。"
        ));
        assertThat(oDocV2.getBody().path("versionNo").asInt()).isEqualTo(2);

        // 3. 多租户与作用域隔离校验
        // 同租户 ally 能搜到企业公共规范，搜不到 alice 个人备忘录
        JsonNode allyOrgHits = postJson(ally, "/api/knowledge/search", Map.of("query", "报销审批规则")).getBody();
        assertThat(allyOrgHits.size()).isGreaterThanOrEqualTo(1);
        JsonNode allyPrivHits = postJson(ally, "/api/knowledge/search", Map.of("query", "ALPHA-9988")).getBody();
        assertThat(allyPrivHits.size()).isZero();

        // 跨租户 bob 既搜不到 alice 个人备忘录，也搜不到 tenant-a 的企业公共规范
        JsonNode bobHits = postJson(bob, "/api/knowledge/search", Map.of("query", "报销审批规则")).getBody();
        assertThat(bobHits.size()).isZero();

        // 4. Agent SEARCH_KNOWLEDGE 问答返回可追溯引用（文档名、版本、章节、片段）
        var kbTurn = postJson(alice, "/api/runs/assistant", Map.of(
                "domainId", "general",
                "sessionId", "s-v08",
                "clientRequestId", "req-kb-1",
                "goal", "知识库里的报销审批规范是什么？"
        ));
        assertThat(kbTurn.getStatusCode().value()).isEqualTo(200);
        String kbTurnId = kbTurn.getBody().path("runId").asText();
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            JsonNode snap = alice.getForObject("/api/runs/assistant/" + kbTurnId, JsonNode.class);
            assertThat(snap.path("state").asText()).isEqualTo("COMPLETED");
            assertThat(snap.path("citations").size()).isGreaterThanOrEqualTo(1);
            assertThat(snap.path("citations").get(0).path("docTitle").asText()).contains("报销审批规范");
            assertThat(snap.path("report").path("executiveSummary").asText()).contains("部门经理");
        });

        // 5. 上传 CSV 表格文件 -> 预览 Schema/统计 -> 作为附件传入助手轮次
        byte[] csvBytes = "dept,cost\nR&D,12000\nSales,8000\nOps,5000\n".getBytes(StandardCharsets.UTF_8);
        var uploaded = uploadMultipart(alice, "/api/files/upload", "budget.csv", csvBytes,
                Map.of("projectId", "general", "indexToKb", "false"));
        assertThat(uploaded.getStatusCode().value()).isEqualTo(201);
        String fileId = uploaded.getBody().path("file").path("fileId").asText();
        assertThat(uploaded.getBody().path("tabular").path("totalRows").asInt()).isEqualTo(3);

        // 跨租户无法读取/下载 alice 的文件
        assertThat(bob.getForEntity("/api/files/uploaded/" + fileId, String.class).getStatusCode().value()).isEqualTo(404);
        assertThat(bob.getForEntity("/api/files/uploaded/" + fileId + "/download", byte[].class).getStatusCode().value()).isEqualTo(404);

        // 在对话中附加文件执行解读
        var fileTurn = postJson(alice, "/api/runs/assistant", Map.of(
                "domainId", "general",
                "sessionId", "s-v08",
                "clientRequestId", "req-file-1",
                "goal", "解读这份附件的部门费用统计",
                "fileIds", List.of(fileId)
        ));
        assertThat(fileTurn.getStatusCode().value()).isEqualTo(200);
        String fileTurnId = fileTurn.getBody().path("runId").asText();
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            JsonNode snap = alice.getForObject("/api/runs/assistant/" + fileTurnId, JsonNode.class);
            assertThat(snap.path("state").asText()).isEqualTo("COMPLETED");
            assertThat(snap.path("report").path("executiveSummary").asText()).contains("25000");
            assertThat(snap.path("citations").size()).isGreaterThanOrEqualTo(1);
        });

        // 6. 导出成果文件（XLSX / MD / CSV）并鉴权下载校验
        var artXlsx = postJson(alice, "/api/files/artifacts/export", Map.of("runId", kbTurnId, "format", "xlsx"));
        assertThat(artXlsx.getStatusCode().value()).isEqualTo(201);
        String artId = artXlsx.getBody().path("artifactId").asText();

        ResponseEntity<byte[]> dl = alice.getForEntity("/api/files/artifacts/" + artId + "/download", byte[].class);
        assertThat(dl.getStatusCode().value()).isEqualTo(200);
        assertThat(dl.getBody()).isNotNull();
        assertThat(dl.getBody()[0]).isEqualTo((byte) 'P');
        assertThat(dl.getBody()[1]).isEqualTo((byte) 'K');
        // 导出的 XLSX 可被解析引擎完整读回
        var roundTrip = ingestion.ingest("exported.xlsx", dl.getBody());
        assertThat(roundTrip.tabular()).isNotNull();
        assertThat(roundTrip.tabular().totalRows()).isGreaterThanOrEqualTo(1);

        // 跨租户 bob 无法下载 alice 的成果文件
        assertThat(bob.getForEntity("/api/files/artifacts/" + artId + "/download", byte[].class).getStatusCode().value()).isEqualTo(404);
    }

    private static byte[] buildSimpleDocx(String heading, String body) throws Exception {
        String xml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>%s</w:t></w:r></w:p>
                    <w:p><w:r><w:t>%s</w:t></w:r></w:p>
                  </w:body>
                </w:document>
                """.formatted(heading, body);
        return buildZipWithSingleXml("word/document.xml", xml);
    }

    private static byte[] buildZipWithSingleXml(String entryName, String xml) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(xml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static byte[] buildSimplePdf(String text) {
        String pdf = "%PDF-1.4\n1 0 obj<<>>endobj\n2 0 obj<< /Length 48 >>\nstream\nBT /F1 12 Tf (" + text + ") Tj ET\nendstream\nendobj\n%%EOF\n";
        return pdf.getBytes(StandardCharsets.ISO_8859_1);
    }
}
