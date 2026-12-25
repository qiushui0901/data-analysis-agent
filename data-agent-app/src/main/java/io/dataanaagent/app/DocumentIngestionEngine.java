package io.dataanaagent.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * v0.8 安全文档解析、结构化分块、表格识别与标准 XLSX 生成引擎（零外部脆弱依赖，纯 JDK 17 实现）：
 * - 支持 Markdown、TXT、CSV、JSON、HTML、XLSX、DOCX 与基础 PDF 文本提取；
 * - 严格安全校验：大小上限、扩展名白名单、魔数校验、防路径穿越、防 ZIP 炸弹/解压超限、禁用 XXE 与脚本注入；
 * - 保留章节标题路径与页码/行号/Sheet 名位置元信息，支持精准引用溯源。
 */
@Component
class DocumentIngestionEngine {

    static final long MAX_FILE_BYTES = 10L * 1024 * 1024; // 10 MB
    static final int MAX_ZIP_ENTRIES = 500;
    static final long MAX_ZIP_UNCOMPRESSED_BYTES = 20L * 1024 * 1024; // 20 MB
    static final int MAX_ZIP_RATIO = 100;
    static final int MAX_PDF_INFLATE_BYTES = 8 * 1024 * 1024;
    static final int CHUNK_TARGET_CHARS = 700;
    static final int MAX_PREVIEW_ROWS = 20;

    static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "md", "markdown", "txt", "csv", "json", "html", "htm", "xlsx", "docx", "pdf"
    );

    private static final Pattern SCRIPT_STYLE_PATTERN = Pattern.compile(
            "(?is)<(script|style|noscript|iframe|object|embed)[^>]*>.*?</\\1>");
    private static final Pattern HTML_HEADING_PATTERN = Pattern.compile("(?is)<h([1-4])[^>]*>(.*?)</h\\1>");
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("(?is)<[^>]+>");
    private static final Pattern MD_HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+?)\\s*$");
    private static final Pattern CELL_COL_PATTERN = Pattern.compile("^([A-Z]+)(\\d+)$");

    record ParsedChunk(
            int index,
            String headingPath,
            String locationLabel,
            String content
    ) {}

    record ColumnProfile(
            String name,
            String inferredType,
            int nonNullCount,
            int nullCount,
            Double min,
            Double max,
            Double sum,
            Double avg
    ) {}

    record TabularProfile(
            String sheetName,
            List<String> columns,
            int totalRows,
            List<ColumnProfile> schema,
            List<List<String>> previewRows
    ) {}

    record IngestedDocument(
            String cleanFileName,
            String ext,
            String mimeType,
            String sha256,
            long sizeBytes,
            String summary,
            List<ParsedChunk> chunks,
            TabularProfile tabular,
            Map<String, Object> metadata
    ) {}

    private final ObjectMapper json;

    DocumentIngestionEngine(ObjectMapper json) {
        this.json = json;
    }

    /**
     * 校验文件名并去除危险字符，防御路径穿越与非法扩展名。
     */
    String sanitizeFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        String trimmed = rawName.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法文件名：禁止包含路径分隔符或相对路径");
        }
        String cleaned = trimmed.replaceAll("[\\p{Cntrl}]", "");
        if (cleaned.isBlank() || cleaned.length() > 180) {
            throw new IllegalArgumentException("文件名长度不合法");
        }
        String ext = extensionOf(cleaned);
        if (!ALLOWED_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("不支持的文件类型：." + ext + "（仅允许 md/txt/csv/json/html/xlsx/docx/pdf）");
        }
        return cleaned;
    }

    static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) return "";
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static String mimeForExt(String ext) {
        return switch (ext) {
            case "md", "markdown" -> "text/markdown; charset=utf-8";
            case "txt" -> "text/plain; charset=utf-8";
            case "csv" -> "text/csv; charset=utf-8";
            case "json" -> "application/json; charset=utf-8";
            case "html", "htm" -> "text/html; charset=utf-8";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pdf" -> "application/pdf";
            default -> "application/octet-stream";
        };
    }

    /**
     * 安全解析目标存储路径，确保严格落在基础目录内（防路径穿越）。
     */
    static Path resolveSafePath(Path baseDir, String relativeFileName) {
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        Path target = normalizedBase.resolve(relativeFileName).normalize();
        if (!target.startsWith(normalizedBase)) {
            throw new SecurityException("检测到路径穿越风险，已拒绝访问");
        }
        return target;
    }

    /**
     * 完整入口：校验安全性 -> 格式识别 -> 解析清洗 -> 结构化分块 -> 生成表格画像与摘要。
     */
    IngestedDocument ingest(String rawFileName, byte[] bytes) {
        String cleanName = sanitizeFileName(rawFileName);
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("文件内容不能为空");
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("文件大小超过上限（最大允许 10 MB）");
        }
        String ext = extensionOf(cleanName);
        validateMagicAndContent(ext, bytes);
        String sha256 = sha256Hex(bytes);

        List<ParsedChunk> chunks;
        TabularProfile tabular = null;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("format", ext);
        meta.put("sha256", sha256);

        switch (ext) {
            case "md", "markdown" -> chunks = parseMarkdown(decodeUtf8(bytes));
            case "txt" -> chunks = parsePlainText(decodeUtf8(bytes));
            case "csv" -> {
                var csv = parseCsv(decodeUtf8(bytes), "CSV");
                chunks = csv.chunks();
                tabular = csv.tabular();
                meta.put("rows", tabular.totalRows());
                meta.put("columns", tabular.columns().size());
            }
            case "json" -> {
                var parsed = parseJson(decodeUtf8(bytes));
                chunks = parsed.chunks();
                tabular = parsed.tabular();
            }
            case "html", "htm" -> chunks = parseHtml(decodeUtf8(bytes));
            case "xlsx" -> {
                var xl = parseXlsx(bytes);
                chunks = xl.chunks();
                tabular = xl.tabular();
                meta.put("sheets", xl.sheetCount());
                if (tabular != null) {
                    meta.put("rows", tabular.totalRows());
                    meta.put("columns", tabular.columns().size());
                }
            }
            case "docx" -> chunks = parseDocx(bytes);
            case "pdf" -> {
                var pdf = parsePdf(bytes);
                chunks = pdf.chunks();
                meta.put("pages", pdf.pageCount());
                if (pdf.warning() != null) meta.put("parserNote", pdf.warning());
            }
            default -> throw new IllegalArgumentException("不支持的文件类型：" + ext);
        }

        if (chunks.isEmpty()) {
            chunks = List.of(new ParsedChunk(0, cleanName, "全文", "（文档未提取到可索引正文，可能为纯图片或空文件）"));
        }
        String summary = buildSummary(cleanName, chunks, tabular);
        meta.put("chunkCount", chunks.size());

        return new IngestedDocument(
                cleanName, ext, mimeForExt(ext), sha256, bytes.length, summary, chunks, tabular, meta
        );
    }

    private void validateMagicAndContent(String ext, byte[] bytes) {
        if ("xlsx".equals(ext) || "docx".equals(ext)) {
            if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K' || bytes[2] != 0x03 || bytes[3] != 0x04) {
                throw new IllegalArgumentException("文件内容与 ." + ext + " 格式不匹配（缺少有效 OOXML/ZIP 文件头）");
            }
            return;
        }
        if ("pdf".equals(ext)) {
            String header = new String(bytes, 0, Math.min(8, bytes.length), StandardCharsets.ISO_8859_1);
            if (!header.startsWith("%PDF-")) {
                throw new IllegalArgumentException("文件内容不是合法的 PDF 文档");
            }
            return;
        }
        // 文本类格式拒绝包含二进制 NUL 字节的伪装文件
        int checkLen = Math.min(bytes.length, 4096);
        for (int i = 0; i < checkLen; i++) {
            if (bytes[i] == 0) {
                throw new IllegalArgumentException("文本类文件包含非法二进制内容，已拒绝解析");
            }
        }
    }

    private static String decodeUtf8(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    // ==================== Markdown 解析与章节树分块 ====================
    private List<ParsedChunk> parseMarkdown(String text) {
        String[] lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        Deque<Map.Entry<Integer, String>> headingStack = new ArrayDeque<>();
        List<ParsedChunk> chunks = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int startLine = 1;
        String currentHeading = "正文";

        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String line = lines[i];
            Matcher m = MD_HEADING_PATTERN.matcher(line);
            if (m.matches()) {
                if (!buf.toString().isBlank()) {
                    emitTextChunks(chunks, currentHeading, startLine, lineNo - 1, buf.toString());
                    buf.setLength(0);
                }
                int level = m.group(1).length();
                String title = m.group(2).trim();
                while (!headingStack.isEmpty() && headingStack.peek().getKey() >= level) {
                    headingStack.pop();
                }
                headingStack.push(Map.entry(level, title));
                List<String> parts = new ArrayList<>();
                headingStack.descendingIterator().forEachRemaining(e -> parts.add(e.getValue()));
                currentHeading = String.join(" > ", parts);
                startLine = lineNo;
                buf.append(line).append("\n");
            } else {
                buf.append(line).append("\n");
                if (buf.length() >= CHUNK_TARGET_CHARS && line.isBlank()) {
                    emitTextChunks(chunks, currentHeading, startLine, lineNo, buf.toString());
                    buf.setLength(0);
                    startLine = lineNo + 1;
                }
            }
        }
        if (!buf.toString().isBlank()) {
            emitTextChunks(chunks, currentHeading, startLine, lines.length, buf.toString());
        }
        return chunks;
    }

    // ==================== 纯文本分块 ====================
    private List<ParsedChunk> parsePlainText(String text) {
        String[] lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        List<ParsedChunk> chunks = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int startLine = 1;
        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            buf.append(lines[i]).append("\n");
            if (buf.length() >= CHUNK_TARGET_CHARS && (lines[i].isBlank() || buf.length() >= CHUNK_TARGET_CHARS + 200)) {
                emitTextChunks(chunks, "正文", startLine, lineNo, buf.toString());
                buf.setLength(0);
                startLine = lineNo + 1;
            }
        }
        if (!buf.toString().isBlank()) {
            emitTextChunks(chunks, "正文", startLine, lines.length, buf.toString());
        }
        return chunks;
    }

    // ==================== HTML 净化（禁用脚本）与结构化分块 ====================
    private List<ParsedChunk> parseHtml(String rawHtml) {
        String stripped = SCRIPT_STYLE_PATTERN.matcher(rawHtml).replaceAll("\n");
        // 将标题标记为分段锚点，保留章节路径
        StringBuffer withMarkers = new StringBuffer();
        Matcher hm = HTML_HEADING_PATTERN.matcher(stripped);
        while (hm.find()) {
            int level = Integer.parseInt(hm.group(1));
            String headingText = unescapeHtml(HTML_TAG_PATTERN.matcher(hm.group(2)).replaceAll(" ")).trim();
            hm.appendReplacement(withMarkers, Matcher.quoteReplacement("\n" + "#".repeat(level) + " " + headingText + "\n"));
        }
        hm.appendTail(withMarkers);
        String plain = withMarkers.toString()
                .replaceAll("(?i)<(br|p|div|li|tr|section|article|h[1-6])[^>]*>", "\n")
                .replaceAll("(?i)</(p|div|li|tr|section|article)>", "\n");
        plain = unescapeHtml(HTML_TAG_PATTERN.matcher(plain).replaceAll(" "));
        plain = plain.replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
        return parseMarkdown(plain);
    }

    private static String unescapeHtml(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }

    // ==================== JSON 解析 ====================
    private record TabularParseResult(List<ParsedChunk> chunks, TabularProfile tabular, int sheetCount) {}

    private TabularParseResult parseJson(String text) {
        JsonNode root;
        try {
            root = json.readTree(text);
        } catch (Exception ex) {
            throw new IllegalArgumentException("JSON 文件格式无效：" + ex.getMessage());
        }
        List<ParsedChunk> chunks = new ArrayList<>();
        TabularProfile tabular = null;
        if (root.isArray() && !root.isEmpty() && root.get(0).isObject()) {
            Set<String> colSet = new LinkedHashSet<>();
            for (int i = 0; i < Math.min(root.size(), 50); i++) {
                if (root.get(i).isObject()) {
                    root.get(i).fieldNames().forEachRemaining(colSet::add);
                }
            }
            List<String> cols = new ArrayList<>(colSet);
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode item : root) {
                if (!item.isObject()) continue;
                List<String> row = new ArrayList<>(cols.size());
                for (String c : cols) {
                    JsonNode v = item.get(c);
                    row.add(v == null || v.isNull() ? "" : (v.isValueNode() ? v.asText() : v.toString()));
                }
                rows.add(row);
            }
            tabular = buildTabularProfile("JSON", cols, rows);
            chunks = chunkTabular("JSON", cols, rows);
        } else if (root.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = root.fields();
            while (it.hasNext()) {
                var e = it.next();
                String section = "$." + e.getKey();
                String body = e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toPrettyString();
                emitTextChunks(chunks, section, 1, 1, e.getKey() + ":\n" + body);
            }
        } else {
            emitTextChunks(chunks, "$", 1, 1, root.toPrettyString());
        }
        return new TabularParseResult(chunks, tabular, 1);
    }

    // ==================== CSV 解析与统计画像 ====================
    private TabularParseResult parseCsv(String text, String sheetName) {
        List<List<String>> allRows = parseCsvRows(text);
        if (allRows.isEmpty()) {
            return new TabularParseResult(List.of(), new TabularProfile(sheetName, List.of(), 0, List.of(), List.of()), 1);
        }
        List<String> headers = new ArrayList<>();
        List<String> rawHeader = allRows.get(0);
        for (int i = 0; i < rawHeader.size(); i++) {
            String h = rawHeader.get(i).trim();
            headers.add(h.isEmpty() ? "col_" + (i + 1) : h);
        }
        List<List<String>> dataRows = new ArrayList<>();
        for (int r = 1; r < allRows.size(); r++) {
            List<String> row = allRows.get(r);
            if (row.stream().allMatch(String::isBlank)) continue;
            List<String> normalized = new ArrayList<>(headers.size());
            for (int c = 0; c < headers.size(); c++) {
                normalized.add(c < row.size() ? row.get(c).trim() : "");
            }
            dataRows.add(normalized);
        }
        TabularProfile profile = buildTabularProfile(sheetName, headers, dataRows);
        List<ParsedChunk> chunks = chunkTabular(sheetName, headers, dataRows);
        return new TabularParseResult(chunks, profile, 1);
    }

    static List<List<String>> parseCsvRows(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else {
                if (ch == '"' && field.isEmpty()) {
                    inQuotes = true;
                } else if (ch == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (ch == '\r') {
                    if (i + 1 < len && text.charAt(i + 1) == '\n') i++;
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (ch == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(ch);
                }
            }
        }
        if (!field.isEmpty() || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    // ==================== OOXML XLSX 解析（防 ZIP 炸弹 + 禁用 XXE） ====================
    private TabularParseResult parseXlsx(byte[] bytes) {
        Map<String, byte[]> entries = readZipSafely(bytes);
        List<String> sharedStrings = parseSharedStrings(entries.get("xl/sharedStrings.xml"));
        List<Map.Entry<String, String>> sheets = resolveXlsxSheets(entries);

        List<ParsedChunk> allChunks = new ArrayList<>();
        TabularProfile primaryTabular = null;
        int parsedSheets = 0;

        for (var sheet : sheets) {
            String sheetName = sheet.getKey();
            byte[] sheetXml = entries.get(sheet.getValue());
            if (sheetXml == null) continue;
            parsedSheets++;
            List<List<String>> rows = parseXlsxSheetRows(sheetXml, sharedStrings);
            if (rows.isEmpty()) continue;

            int maxCols = rows.stream().mapToInt(List::size).max().orElse(0);
            List<String> headers = new ArrayList<>(maxCols);
            List<String> first = rows.get(0);
            for (int c = 0; c < maxCols; c++) {
                String h = c < first.size() ? first.get(c).trim() : "";
                headers.add(h.isEmpty() ? "col_" + (c + 1) : h);
            }
            List<List<String>> dataRows = new ArrayList<>();
            for (int r = 1; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                if (row.stream().allMatch(String::isBlank)) continue;
                List<String> norm = new ArrayList<>(maxCols);
                for (int c = 0; c < maxCols; c++) {
                    norm.add(c < row.size() ? row.get(c).trim() : "");
                }
                dataRows.add(norm);
            }
            if (primaryTabular == null) {
                primaryTabular = buildTabularProfile(sheetName, headers, dataRows);
            }
            List<ParsedChunk> sheetChunks = chunkTabular("Sheet:" + sheetName, headers, dataRows);
            for (ParsedChunk pc : sheetChunks) {
                allChunks.add(new ParsedChunk(allChunks.size(), pc.headingPath(), pc.locationLabel(), pc.content()));
            }
        }
        return new TabularParseResult(allChunks, primaryTabular, Math.max(1, parsedSheets));
    }

    private List<String> parseSharedStrings(byte[] xmlBytes) {
        if (xmlBytes == null) return List.of();
        Document doc = parseXmlSafely(xmlBytes);
        NodeList sis = doc.getElementsByTagNameNS("*", "si");
        List<String> result = new ArrayList<>(sis.getLength());
        for (int i = 0; i < sis.getLength(); i++) {
            result.add(sis.item(i).getTextContent());
        }
        return result;
    }

    private List<Map.Entry<String, String>> resolveXlsxSheets(Map<String, byte[]> entries) {
        List<Map.Entry<String, String>> out = new ArrayList<>();
        byte[] wbBytes = entries.get("xl/workbook.xml");
        if (wbBytes == null) {
            for (String k : new TreeSet<>(entries.keySet())) {
                if (k.startsWith("xl/worksheets/sheet") && k.endsWith(".xml")) {
                    out.add(Map.entry(k.substring("xl/worksheets/".length(), k.length() - 4), k));
                }
            }
            return out;
        }
        Map<String, String> relMap = new HashMap<>();
        byte[] relsBytes = entries.get("xl/_rels/workbook.xml.rels");
        if (relsBytes != null) {
            Document rdoc = parseXmlSafely(relsBytes);
            NodeList rels = rdoc.getElementsByTagNameNS("*", "Relationship");
            for (int i = 0; i < rels.getLength(); i++) {
                Element e = (Element) rels.item(i);
                String target = e.getAttribute("Target");
                if (target.startsWith("/")) target = target.substring(1);
                else if (!target.startsWith("xl/")) target = "xl/" + target;
                relMap.put(e.getAttribute("Id"), target);
            }
        }
        Document wb = parseXmlSafely(wbBytes);
        NodeList sheets = wb.getElementsByTagNameNS("*", "sheet");
        for (int i = 0; i < sheets.getLength(); i++) {
            Element e = (Element) sheets.item(i);
            String name = e.getAttribute("name");
            String rId = e.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id");
            if (rId == null || rId.isBlank()) rId = e.getAttribute("r:id");
            String path = relMap.getOrDefault(rId, "xl/worksheets/sheet" + (i + 1) + ".xml");
            out.add(Map.entry(name == null || name.isBlank() ? "Sheet" + (i + 1) : name, path));
        }
        return out;
    }

    private List<List<String>> parseXlsxSheetRows(byte[] xmlBytes, List<String> sharedStrings) {
        Document doc = parseXmlSafely(xmlBytes);
        NodeList rowNodes = doc.getElementsByTagNameNS("*", "row");
        List<List<String>> rows = new ArrayList<>();
        for (int r = 0; r < rowNodes.getLength(); r++) {
            Element rowEl = (Element) rowNodes.item(r);
            NodeList cells = rowEl.getElementsByTagNameNS("*", "c");
            Map<Integer, String> byCol = new TreeMap<>();
            int maxCol = -1;
            for (int c = 0; c < cells.getLength(); c++) {
                Element cell = (Element) cells.item(c);
                String ref = cell.getAttribute("r");
                int colIdx = ref != null && !ref.isBlank() ? columnIndexFromRef(ref) : (maxCol + 1);
                if (colIdx < 0) colIdx = maxCol + 1;
                maxCol = Math.max(maxCol, colIdx);
                String type = cell.getAttribute("t");
                String val = extractXlsxCellValue(cell, type, sharedStrings);
                byCol.put(colIdx, val);
            }
            if (maxCol < 0) continue;
            List<String> row = new ArrayList<>(maxCol + 1);
            for (int c = 0; c <= maxCol; c++) {
                row.add(byCol.getOrDefault(c, ""));
            }
            rows.add(row);
        }
        return rows;
    }

    private static String extractXlsxCellValue(Element cell, String type, List<String> sharedStrings) {
        if ("inlineStr".equals(type)) {
            NodeList ts = cell.getElementsByTagNameNS("*", "t");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < ts.getLength(); i++) sb.append(ts.item(i).getTextContent());
            return sb.toString();
        }
        NodeList vs = cell.getElementsByTagNameNS("*", "v");
        if (vs.getLength() == 0) return "";
        String raw = vs.item(0).getTextContent();
        if ("s".equals(type)) {
            try {
                int idx = Integer.parseInt(raw.trim());
                return (idx >= 0 && idx < sharedStrings.size()) ? sharedStrings.get(idx) : "";
            } catch (NumberFormatException ignored) {
                return raw;
            }
        }
        if ("b".equals(type)) return "1".equals(raw.trim()) ? "true" : "false";
        return raw;
    }

    private static int columnIndexFromRef(String ref) {
        Matcher m = CELL_COL_PATTERN.matcher(ref.toUpperCase(Locale.ROOT));
        if (!m.matches()) return -1;
        String letters = m.group(1);
        int idx = 0;
        for (int i = 0; i < letters.length(); i++) {
            idx = idx * 26 + (letters.charAt(i) - 'A' + 1);
        }
        return idx - 1;
    }

    // ==================== OOXML DOCX 解析（防 ZIP 炸弹 + 禁用 XXE） ====================
    private List<ParsedChunk> parseDocx(byte[] bytes) {
        Map<String, byte[]> entries = readZipSafely(bytes);
        byte[] docXml = entries.get("word/document.xml");
        if (docXml == null) {
            throw new IllegalArgumentException("DOCX 文件缺少 word/document.xml");
        }
        Document doc = parseXmlSafely(docXml);
        NodeList paragraphs = doc.getElementsByTagNameNS("*", "p");
        List<ParsedChunk> chunks = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        String currentHeading = "正文";
        int startPara = 1;

        for (int i = 0; i < paragraphs.getLength(); i++) {
            Element p = (Element) paragraphs.item(i);
            String text = extractDocxParagraphText(p).trim();
            if (text.isEmpty()) continue;
            String style = extractDocxParagraphStyle(p);
            boolean isHeading = style != null && (style.toLowerCase(Locale.ROOT).startsWith("heading") || style.contains("标题"));
            if (isHeading) {
                if (!buf.toString().isBlank()) {
                    emitTextChunks(chunks, currentHeading, startPara, i, buf.toString(), "P");
                    buf.setLength(0);
                }
                currentHeading = text;
                startPara = i + 1;
            }
            buf.append(text).append("\n");
            if (buf.length() >= CHUNK_TARGET_CHARS) {
                emitTextChunks(chunks, currentHeading, startPara, i + 1, buf.toString(), "P");
                buf.setLength(0);
                startPara = i + 2;
            }
        }
        if (!buf.toString().isBlank()) {
            emitTextChunks(chunks, currentHeading, startPara, paragraphs.getLength(), buf.toString(), "P");
        }
        return chunks;
    }

    private static String extractDocxParagraphText(Element p) {
        NodeList ts = p.getElementsByTagNameNS("*", "t");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ts.getLength(); i++) sb.append(ts.item(i).getTextContent());
        return sb.toString();
    }

    private static String extractDocxParagraphStyle(Element p) {
        NodeList styles = p.getElementsByTagNameNS("*", "pStyle");
        if (styles.getLength() == 0) return null;
        Node attr = styles.item(0).getAttributes().getNamedItemNS("*", "val");
        if (attr != null) return attr.getNodeValue();
        Node fallback = styles.item(0).getAttributes().getNamedItem("w:val");
        return fallback == null ? null : fallback.getNodeValue();
    }

    // ==================== 基础 PDF 文本提取（支持未压缩与 FlateDecode 文本流） ====================
    private record PdfParseResult(List<ParsedChunk> chunks, int pageCount, String warning) {}

    private PdfParseResult parsePdf(byte[] bytes) {
        String latin = new String(bytes, StandardCharsets.ISO_8859_1);
        List<String> extractedStreams = new ArrayList<>();
        int idx = 0;
        int totalInflated = 0;
        while ((idx = latin.indexOf("stream", idx)) >= 0) {
            int start = idx + 6;
            if (start < bytes.length && bytes[start] == '\r') start++;
            if (start < bytes.length && bytes[start] == '\n') start++;
            int end = latin.indexOf("endstream", start);
            if (end < 0) break;
            int streamLen = Math.max(0, end - start);
            byte[] raw = Arrays.copyOfRange(bytes, start, end);
            String dictBefore = latin.substring(Math.max(0, idx - 220), idx);
            byte[] decoded = raw;
            if (dictBefore.contains("/FlateDecode")) {
                decoded = inflateBounded(raw, MAX_PDF_INFLATE_BYTES - totalInflated);
                totalInflated += decoded.length;
            }
            String streamText = extractPdfOperators(new String(decoded, StandardCharsets.ISO_8859_1));
            if (!streamText.isBlank()) extractedStreams.add(streamText);
            idx = end + 9;
            if (totalInflated >= MAX_PDF_INFLATE_BYTES) break;
        }
        // 同时兼容直接写在页面对象里的未压缩文本操作符
        if (extractedStreams.isEmpty()) {
            String direct = extractPdfOperators(latin);
            if (!direct.isBlank()) extractedStreams.add(direct);
        }

        List<ParsedChunk> chunks = new ArrayList<>();
        for (int p = 0; p < extractedStreams.size(); p++) {
            String pageLabel = "Page " + (p + 1);
            String text = extractedStreams.get(p).trim();
            if (!text.isEmpty()) {
                chunks.add(new ParsedChunk(chunks.size(), pageLabel, pageLabel, text));
            }
        }
        String warning = chunks.isEmpty()
                ? "未提取到明文文本，当前内置 PDF 解析器仅支持标准明文/FlateDecode 文本流（扫描件或自定义 CMap 字体需外部 OCR）"
                : null;
        return new PdfParseResult(chunks, Math.max(1, extractedStreams.size()), warning);
    }

    private static byte[] inflateBounded(byte[] input, int maxOut) {
        if (maxOut <= 0) return new byte[0];
        Inflater inflater = new Inflater();
        inflater.setInput(input);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try {
            while (!inflater.finished() && out.size() < maxOut) {
                int n = inflater.inflate(buf);
                if (n <= 0) break;
                out.write(buf, 0, Math.min(n, maxOut - out.size()));
            }
        } catch (DataFormatException ignored) {
            return new byte[0];
        } finally {
            inflater.end();
        }
        return out.toByteArray();
    }

    private static String extractPdfOperators(String content) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = content.length();
        while (i < n) {
            if (content.charAt(i) == '(') {
                StringBuilder lit = new StringBuilder();
                int depth = 1;
                i++;
                while (i < n && depth > 0) {
                    char c = content.charAt(i++);
                    if (c == '\\' && i < n) {
                        char esc = content.charAt(i++);
                        switch (esc) {
                            case 'n' -> lit.append('\n');
                            case 'r' -> lit.append('\r');
                            case 't' -> lit.append('\t');
                            case '(', ')', '\\' -> lit.append(esc);
                            default -> lit.append(esc);
                        }
                    } else if (c == '(') {
                        depth++;
                        lit.append(c);
                    } else if (c == ')') {
                        depth--;
                        if (depth > 0) lit.append(c);
                    } else if (c >= 32 || c == '\n' || c == '\t') {
                        lit.append(c);
                    }
                }
                int look = i;
                while (look < n && Character.isWhitespace(content.charAt(look))) look++;
                String tail = content.substring(look, Math.min(n, look + 6));
                if (tail.startsWith("Tj") || tail.startsWith("'") || tail.startsWith("\"") || tail.startsWith("]")) {
                    String s = lit.toString().trim();
                    if (!s.isEmpty()) out.append(s).append(' ');
                }
            } else {
                i++;
            }
        }
        return out.toString().replaceAll("\\s+", " ").trim();
    }

    // ==================== 安全 ZIP 读取与 XXE 禁用 XML 解析 ====================
    private Map<String, byte[]> readZipSafely(byte[] bytes) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        int count = 0;
        long totalBytes = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            byte[] buf = new byte[8192];
            while ((entry = zis.getNextEntry()) != null) {
                count++;
                if (count > MAX_ZIP_ENTRIES) {
                    throw new IllegalArgumentException("压缩包条目数超过安全上限（防 ZIP 炸弹拦截）");
                }
                String name = entry.getName();
                if (name.contains("..") || name.startsWith("/") || name.startsWith("\\")) {
                    throw new IllegalArgumentException("压缩包内包含非法路径条目：" + name);
                }
                if (entry.isDirectory()) continue;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                long entryUncompressed = 0;
                int n;
                while ((n = zis.read(buf)) > 0) {
                    entryUncompressed += n;
                    totalBytes += n;
                    if (totalBytes > MAX_ZIP_UNCOMPRESSED_BYTES) {
                        throw new IllegalArgumentException("压缩包解压体积超过安全上限（防 ZIP 炸弹拦截）");
                    }
                    out.write(buf, 0, n);
                }
                long compressed = entry.getCompressedSize();
                if (compressed > 0 && entryUncompressed > 100_000 && (entryUncompressed / compressed) > MAX_ZIP_RATIO) {
                    throw new IllegalArgumentException("压缩包压缩比异常（防 ZIP 炸弹拦截）");
                }
                entries.put(name, out.toByteArray());
            }
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (IOException ex) {
            throw new IllegalArgumentException("压缩文档损坏或无法读取：" + ex.getMessage());
        }
        return entries;
    }

    private Document parseXmlSafely(byte[] xmlBytes) {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            DocumentBuilder builder = dbf.newDocumentBuilder();
            return builder.parse(new ByteArrayInputStream(xmlBytes));
        } catch (Exception ex) {
            throw new IllegalArgumentException("XML 结构解析失败或命中 XXE 安全拦截");
        }
    }

    // ==================== 表格画像与分块辅助 ====================
    private TabularProfile buildTabularProfile(String sheetName, List<String> columns, List<List<String>> rows) {
        List<ColumnProfile> schema = new ArrayList<>();
        for (int c = 0; c < columns.size(); c++) {
            int nonNull = 0, nullCnt = 0, numCnt = 0;
            double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY, sum = 0.0;
            for (List<String> row : rows) {
                String val = c < row.size() ? row.get(c) : "";
                if (val == null || val.isBlank()) {
                    nullCnt++;
                    continue;
                }
                nonNull++;
                try {
                    double d = Double.parseDouble(val.replace(",", ""));
                    if (Double.isFinite(d)) {
                        numCnt++;
                        min = Math.min(min, d);
                        max = Math.max(max, d);
                        sum += d;
                    }
                } catch (NumberFormatException ignored) {
                    // 非数值列
                }
            }
            boolean numeric = nonNull > 0 && numCnt == nonNull;
            schema.add(new ColumnProfile(
                    columns.get(c),
                    numeric ? "NUMBER" : "STRING",
                    nonNull,
                    nullCnt,
                    numeric ? round4(min) : null,
                    numeric ? round4(max) : null,
                    numeric ? round4(sum) : null,
                    numeric ? round4(sum / numCnt) : null
            ));
        }
        List<List<String>> preview = rows.subList(0, Math.min(MAX_PREVIEW_ROWS, rows.size()));
        return new TabularProfile(sheetName, columns, rows.size(), schema, preview);
    }

    private List<ParsedChunk> chunkTabular(String prefix, List<String> columns, List<List<String>> rows) {
        List<ParsedChunk> chunks = new ArrayList<>();
        int batch = 25;
        if (rows.isEmpty()) {
            chunks.add(new ParsedChunk(0, prefix, prefix + " 表头", "列名: " + String.join(", ", columns)));
            return chunks;
        }
        for (int start = 0; start < rows.size(); start += batch) {
            int end = Math.min(rows.size(), start + batch);
            StringBuilder sb = new StringBuilder();
            sb.append("字段: ").append(String.join(" | ", columns)).append("\n");
            for (int r = start; r < end; r++) {
                sb.append("第").append(r + 1).append("行: ").append(String.join(" | ", rows.get(r))).append("\n");
            }
            String loc = prefix + " Rows " + (start + 1) + "-" + end;
            chunks.add(new ParsedChunk(chunks.size(), prefix, loc, sb.toString().trim()));
        }
        return chunks;
    }

    private static void emitTextChunks(List<ParsedChunk> chunks, String heading, int startLine, int endLine, String raw) {
        emitTextChunks(chunks, heading, startLine, endLine, raw, "L");
    }

    private static void emitTextChunks(List<ParsedChunk> chunks, String heading, int start, int end, String raw, String locPrefix) {
        String cleaned = raw.trim();
        if (cleaned.isEmpty()) return;
        String baseLoc = start == end ? (locPrefix + start) : (locPrefix + start + "-" + end);
        if (cleaned.length() <= CHUNK_TARGET_CHARS + 250) {
            chunks.add(new ParsedChunk(chunks.size(), heading, baseLoc, cleaned));
            return;
        }
        int offset = 0;
        int part = 1;
        while (offset < cleaned.length()) {
            int cut = Math.min(cleaned.length(), offset + CHUNK_TARGET_CHARS);
            if (cut < cleaned.length()) {
                int nl = cleaned.lastIndexOf('\n', cut);
                int punct = Math.max(cleaned.lastIndexOf('。', cut), cleaned.lastIndexOf('.', cut));
                int best = Math.max(nl, punct);
                if (best > offset + 200) cut = best + 1;
            }
            String piece = cleaned.substring(offset, cut).trim();
            if (!piece.isEmpty()) {
                chunks.add(new ParsedChunk(chunks.size(), heading, baseLoc + "#" + part++, piece));
            }
            offset = cut;
        }
    }

    private static String buildSummary(String fileName, List<ParsedChunk> chunks, TabularProfile tabular) {
        if (tabular != null) {
            return fileName + " · " + tabular.totalRows() + " 行 × " + tabular.columns().size()
                    + " 列（" + String.join("、", tabular.columns().stream().limit(5).toList()) + "）";
        }
        String first = chunks.get(0).content().replaceAll("\\s+", " ").trim();
        return first.length() <= 140 ? first : first.substring(0, 140) + "…";
    }

    // ==================== 标准 OOXML XLSX 导出器（零外部依赖 + 公式注入防护） ====================
    static byte[] writeXlsx(String sheetName, List<String> headers, List<List<Object>> rows) {
        String safeSheet = (sheetName == null || sheetName.isBlank() ? "Sheet1" : sheetName)
                .replaceAll("[\\\\/?*\\[\\]:]", "_");
        if (safeSheet.length() > 31) safeSheet = safeSheet.substring(0, 31);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            writeZipEntry(zos, "[Content_Types].xml", """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                      <Default Extension="xml" ContentType="application/xml"/>
                      <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                      <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                    </Types>
                    """);
            writeZipEntry(zos, "_rels/.rels", """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                    </Relationships>
                    """);
            writeZipEntry(zos, "xl/workbook.xml", """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                              xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                      <sheets>
                        <sheet name="%s" sheetId="1" r:id="rId1"/>
                      </sheets>
                    </workbook>
                    """.formatted(escapeXml(safeSheet)));
            writeZipEntry(zos, "xl/_rels/workbook.xml.rels", """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                    </Relationships>
                    """);

            StringBuilder sheetXml = new StringBuilder();
            sheetXml.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
                    .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
            int rowNum = 1;
            if (headers != null && !headers.isEmpty()) {
                appendXlsxRow(sheetXml, rowNum++, new ArrayList<Object>(headers));
            }
            if (rows != null) {
                for (List<Object> row : rows) {
                    appendXlsxRow(sheetXml, rowNum++, row);
                }
            }
            sheetXml.append("</sheetData></worksheet>");
            writeZipEntry(zos, "xl/worksheets/sheet1.xml", sheetXml.toString());
        } catch (IOException ex) {
            throw new IllegalStateException("生成 XLSX 文件失败", ex);
        }
        return baos.toByteArray();
    }

    private static void appendXlsxRow(StringBuilder sb, int rowNum, List<Object> values) {
        sb.append("<row r=\"").append(rowNum).append("\">");
        for (int c = 0; c < values.size(); c++) {
            String ref = colRef(c) + rowNum;
            Object val = values.get(c);
            if (val instanceof Number num && Double.isFinite(num.doubleValue())) {
                sb.append("<c r=\"").append(ref).append("\"><v>").append(num).append("</v></c>");
            } else {
                String text = val == null ? "" : String.valueOf(val);
                // 防护 Excel 公式注入（以 =/+/-/@ 开头的单元格前缀单引号）
                if (!text.isEmpty() && "=+-@".indexOf(text.charAt(0)) >= 0) {
                    text = "'" + text;
                }
                sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t>")
                        .append(escapeXml(text)).append("</t></is></c>");
            }
        }
        sb.append("</row>");
    }

    private static String colRef(int index) {
        StringBuilder sb = new StringBuilder();
        int n = index;
        while (n >= 0) {
            sb.insert(0, (char) ('A' + (n % 26)));
            n = (n / 26) - 1;
        }
        return sb.toString();
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(bytes);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
