package io.dataanaagent.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Component;

/**
 * v0.8 混合检索与重排引擎（BM25 关键词 + 本地确定性语义 n-gram 向量 / 可选外部 Embedding API）：
 * - 零外部 Key 时 100% 离线确定性可用；
 * - 若环境变量 DATA_AGENT_EMBEDDING_BASE_URL 与 DATA_AGENT_EMBEDDING_API_KEY 已配置（HTTPS 或本机回环），
 *   可选调用 OpenAI-compatible /embeddings 接口，失败时自动无感回退本地语义向量；
 * - 中英文混合分词（英文词元 + 中文单字/双字/三字 n-gram）+ 语义同义词归一 + Okapi BM25 + 余弦相似度加权重排。
 */
@Component
class HybridRetrievalService {

    static final int LOCAL_VECTOR_DIM = 128;
    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    // 通用分析与办公场景轻量同义词簇，提升离线语义召回（零业务硬编码）
    private static final Map<String, String> SYNONYM_MAP = Map.ofEntries(
            Map.entry("成交额", "gmv"), Map.entry("交易额", "gmv"), Map.entry("销售额", "gmv"),
            Map.entry("月收入", "mrr"), Map.entry("经常性收入", "mrr"), Map.entry("订阅收入", "mrr"),
            Map.entry("留存", "retention"), Map.entry("复购", "retention"),
            Map.entry("退款", "refund"), Map.entry("退货", "refund"),
            Map.entry("审批", "approval"), Map.entry("报销", "expense"),
            Map.entry("规范", "policy"), Map.entry("制度", "policy"), Map.entry("口径", "definition"),
            Map.entry("规则", "policy"), Map.entry("公式", "definition"), Map.entry("计算", "definition")
    );

    record IndexedChunk(
            String chunkId,
            String docId,
            String kbId,
            String kbName,
            String scope,
            String docTitle,
            int docVersion,
            String headingPath,
            String locationLabel,
            String content,
            Map<String, Integer> termFreqs,
            int tokenCount,
            double[] vector
    ) {}

    record RankedHit(
            String kbId,
            String kbName,
            String scope,
            String docId,
            String docTitle,
            int docVersion,
            String chunkId,
            String headingPath,
            String locationLabel,
            String snippet,
            double bm25Score,
            double semanticScore,
            double hybridScore
    ) {}

    private final ObjectMapper json;
    private final HttpClient httpClient;

    HybridRetrievalService(ObjectMapper json) {
        this.json = json;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    /**
     * 中英文混合分词并统计词频（用于 BM25 索引）。
     */
    Map<String, Integer> extractTermFrequencies(String text) {
        Map<String, Integer> tf = new LinkedHashMap<>();
        for (String token : tokenize(text)) {
            tf.merge(token, 1, Integer::sum);
        }
        return tf;
    }

    List<String> tokenize(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        String lower = raw.toLowerCase(Locale.ROOT);
        List<String> tokens = new ArrayList<>();

        // 1. 英文/数字词元
        StringBuilder word = new StringBuilder();
        StringBuilder cjkRun = new StringBuilder();
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                flushCjk(cjkRun, tokens);
                word.append(c);
            } else if (isCjk(c)) {
                flushWord(word, tokens);
                cjkRun.append(c);
            } else {
                flushWord(word, tokens);
                flushCjk(cjkRun, tokens);
            }
        }
        flushWord(word, tokens);
        flushCjk(cjkRun, tokens);
        return tokens;
    }

    private static void flushWord(StringBuilder sb, List<String> out) {
        if (sb.isEmpty()) return;
        String w = sb.toString();
        sb.setLength(0);
        if (w.length() >= 2 || Character.isDigit(w.charAt(0))) {
            out.add(w);
            String syn = SYNONYM_MAP.get(w);
            if (syn != null) out.add(syn);
        }
    }

    private static void flushCjk(StringBuilder sb, List<String> out) {
        if (sb.isEmpty()) return;
        String s = sb.toString();
        sb.setLength(0);
        for (int i = 0; i < s.length(); i++) {
            out.add(s.substring(i, i + 1));
            if (i + 2 <= s.length()) {
                String bi = s.substring(i, i + 2);
                out.add(bi);
                String syn = SYNONYM_MAP.get(bi);
                if (syn != null) out.add(syn);
            }
            if (i + 3 <= s.length()) {
                String tri = s.substring(i, i + 3);
                out.add(tri);
                String syn = SYNONYM_MAP.get(tri);
                if (syn != null) out.add(syn);
            }
        }
    }

    private static boolean isCjk(char c) {
        Character.UnicodeBlock b = Character.UnicodeBlock.of(c);
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS;
    }

    /**
     * 生成文档或查询向量：若配置了外部 Embedding API 则优先调用，否则使用本地确定性 128 维语义特征哈希向量。
     */
    double[] embed(String text) {
        Optional<double[]> external = tryExternalEmbedding(text);
        return external.orElseGet(() -> localHashEmbedding(text));
    }

    double[] localHashEmbedding(String text) {
        double[] vec = new double[LOCAL_VECTOR_DIM];
        List<String> tokens = tokenize(text);
        if (tokens.isEmpty()) return vec;
        for (String t : tokens) {
            int h = fnv1a(t);
            int bucket = Math.floorMod(h, LOCAL_VECTOR_DIM);
            double sign = (h & 1) == 0 ? 1.0 : -1.0;
            double weight = t.length() >= 2 ? 1.5 : 0.7;
            vec[bucket] += sign * weight;
            // 二阶特征投影，降低哈希冲突
            int h2 = fnv1a("2#" + t);
            vec[Math.floorMod(h2, LOCAL_VECTOR_DIM)] += ((h2 & 1) == 0 ? 0.5 : -0.5) * weight;
        }
        return l2Normalize(vec);
    }

    /**
     * 可选外部 OpenAI-compatible Embeddings 接入（严格校验 HTTPS/回环地址，失败静默回退本地向量）。
     */
    private Optional<double[]> tryExternalEmbedding(String text) {
        String baseUrl = System.getenv("DATA_AGENT_EMBEDDING_BASE_URL");
        String apiKey = System.getenv("DATA_AGENT_EMBEDDING_API_KEY");
        if (baseUrl == null || baseUrl.isBlank() || apiKey == null || apiKey.isBlank()) {
            return Optional.empty();
        }
        try {
            URI uri = URI.create(baseUrl.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            boolean safe = !host.isBlank() && uri.getUserInfo() == null
                    && ("https".equals(scheme) || ("http".equals(scheme) && LOOPBACK_HOSTS.contains(host)));
            if (!safe) return Optional.empty();
            String model = Optional.ofNullable(System.getenv("DATA_AGENT_EMBEDDING_MODEL"))
                    .filter(s -> !s.isBlank()).orElse("text-embedding-3-small");
            String endpoint = baseUrl.trim().endsWith("/") ? baseUrl.trim() + "embeddings" : baseUrl.trim() + "/embeddings";
            String truncated = text == null ? "" : text.substring(0, Math.min(2000, text.length()));
            String payload = json.writeValueAsString(Map.of("model", model, "input", truncated));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return Optional.empty();
            JsonNode arr = json.readTree(resp.body()).path("data").path(0).path("embedding");
            if (!arr.isArray() || arr.isEmpty()) return Optional.empty();
            double[] vec = new double[arr.size()];
            for (int i = 0; i < arr.size(); i++) vec[i] = arr.get(i).asDouble();
            return Optional.of(l2Normalize(vec));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    /**
     * 对已通过租户与作用域过滤的候选分块执行 BM25 + 语义向量混合检索与重排。
     */
    List<RankedHit> rank(String query, List<IndexedChunk> candidates, int topK) {
        if (query == null || query.isBlank() || candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<String> qTokens = tokenize(query);
        Set<String> uniqueQ = new LinkedHashSet<>(qTokens);
        if (uniqueQ.isEmpty()) return List.of();
        double[] qVec = embed(query);

        int n = candidates.size();
        double avgLen = candidates.stream().mapToInt(c -> Math.max(1, c.tokenCount())).average().orElse(1.0);
        Map<String, Integer> docFreq = new HashMap<>();
        for (String term : uniqueQ) {
            int df = 0;
            for (IndexedChunk c : candidates) {
                if (c.termFreqs().containsKey(term)) df++;
            }
            docFreq.put(term, df);
        }

        double[] rawBm25 = new double[n];
        double[] rawSem = new double[n];
        double[] titleBoost = new double[n];
        double maxBm25 = 0.0;
        String qLower = query.toLowerCase(Locale.ROOT);

        for (int i = 0; i < n; i++) {
            IndexedChunk c = candidates.get(i);
            double bm25 = 0.0;
            int dl = Math.max(1, c.tokenCount());
            for (String term : uniqueQ) {
                int f = c.termFreqs().getOrDefault(term, 0);
                if (f <= 0) continue;
                int df = docFreq.getOrDefault(term, 0);
                double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
                bm25 += idf * (f * (BM25_K1 + 1.0)) / (f + BM25_K1 * (1.0 - BM25_B + BM25_B * dl / avgLen));
            }
            rawBm25[i] = bm25;
            maxBm25 = Math.max(maxBm25, bm25);
            rawSem[i] = Math.max(0.0, cosine(qVec, c.vector()));
            String metaText = ((c.docTitle() == null ? "" : c.docTitle()) + " "
                    + (c.headingPath() == null ? "" : c.headingPath())).toLowerCase(Locale.ROOT);
            long metaHits = uniqueQ.stream().filter(t -> t.length() >= 2 && metaText.contains(t)).count();
            if (metaText.contains(qLower) || metaHits > 0) {
                titleBoost[i] = Math.min(1.0, 0.4 + 0.2 * metaHits);
            }
        }

        List<RankedHit> hits = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double normBm25 = maxBm25 > 0.0 ? (rawBm25[i] / maxBm25) : 0.0;
            double sem = rawSem[i];
            double hybrid = 0.60 * normBm25 + 0.35 * sem + 0.05 * titleBoost[i];
            // 过滤完全不相关的噪声分块
            if (rawBm25[i] <= 0.0 && sem < 0.22 && titleBoost[i] <= 0.0) continue;
            IndexedChunk c = candidates.get(i);
            hits.add(new RankedHit(
                    c.kbId(), c.kbName(), c.scope(),
                    c.docId(), c.docTitle(), c.docVersion(),
                    c.chunkId(), c.headingPath(), c.locationLabel(),
                    buildSnippet(c.content(), uniqueQ),
                    round4(normBm25), round4(sem), round4(hybrid)
            ));
        }
        hits.sort(Comparator.comparingDouble(RankedHit::hybridScore).reversed()
                .thenComparing(RankedHit::docId)
                .thenComparing(RankedHit::chunkId));
        return hits.subList(0, Math.min(Math.max(1, topK), hits.size()));
    }

    private static String buildSnippet(String content, Set<String> terms) {
        if (content == null) return "";
        String flat = content.replaceAll("\\s+", " ").trim();
        if (flat.length() <= 220) return flat;
        String lower = flat.toLowerCase(Locale.ROOT);
        int bestPos = -1;
        for (String t : terms) {
            if (t.length() < 2) continue;
            int p = lower.indexOf(t);
            if (p >= 0 && (bestPos < 0 || p < bestPos)) bestPos = p;
        }
        if (bestPos < 0) return flat.substring(0, 220) + "…";
        int start = Math.max(0, bestPos - 60);
        int end = Math.min(flat.length(), start + 220);
        return (start > 0 ? "…" : "") + flat.substring(start, end) + (end < flat.length() ? "…" : "");
    }

    static double cosine(double[] a, double[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return 0.0;
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot;
    }

    private static double[] l2Normalize(double[] v) {
        double norm = 0.0;
        for (double x : v) norm += x * x;
        if (norm <= 0.0) return v;
        double inv = 1.0 / Math.sqrt(norm);
        for (int i = 0; i < v.length; i++) v[i] *= inv;
        return v;
    }

    private static int fnv1a(String s) {
        int h = 0x811c9dc5;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x01000193;
        }
        return h;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
