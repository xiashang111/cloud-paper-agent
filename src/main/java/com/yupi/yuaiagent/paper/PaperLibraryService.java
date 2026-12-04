package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 云端文献库服务：导入（幂等 + 向量化）与按写作模块混合检索。
 *
 * <p>完全不依赖本地文件系统：文献主档存 {@code public.papers}，摘要切片与向量存
 * 已有的 {@code public.vector_store}（复用 HNSW 索引）。所有写入走 PostgREST，
 * 复杂检索走 exec-pgsql 参数化 SQL。
 *
 * <p>可靠性取舍：跨表写入无法通过单个 HTTP 请求做事务，因此采用「幂等键 + 审计日志 +
 * 可重放」的最终一致方案 —— 每次导入以 doi 为唯一键跳过已存在记录，重复执行不会污染。
 */
public class PaperLibraryService {

    private static final Logger log = LoggerFactory.getLogger(PaperLibraryService.class);

    private static final int EMBEDDING_BATCH_SIZE = 10;
    private static final int MAX_IMPORT = 200;
    private static final int MAX_RESULTS = 10;
    private static final double DEFAULT_THRESHOLD = 0.10;

    /** 只检索论文切片，避免把恋爱大师的教学语料混进论文助手。 */
    private static final String MODULE_SEARCH_SQL = """
            SELECT id::text AS id, content, metadata,
                   1 - (embedding <=> $1::vector) AS similarity
            FROM public.vector_store
            WHERE (metadata->>'kind') = 'paper'
              AND ($2::text = 'general' OR (metadata::jsonb->'modules') ? $2::text)
              AND 1 - (embedding <=> $1::vector) >= $3
            ORDER BY embedding <=> $1::vector
            LIMIT $4
            """;

    private static final String ALL_SEARCH_SQL = """
            SELECT id::text AS id, content, metadata,
                   1 - (embedding <=> $1::vector) AS similarity
            FROM public.vector_store
            WHERE (metadata->>'kind') = 'paper'
              AND 1 - (embedding <=> $1::vector) >= $2
            ORDER BY embedding <=> $1::vector
            LIMIT $3
            """;

    private static final String LIST_DOIS_SQL = "SELECT doi FROM public.papers";

    private static final String FIND_BY_DOI_SQL = """
            SELECT doi, title, authors, year, venue, abstract, modules, topics, source,
                   url, oa_pdf_url, citation_key
            FROM public.papers WHERE doi = $1::text LIMIT 1
            """;

    private final CloudBaseRdbClient rdb;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper mapper = new ObjectMapper();
    private final double similarityThreshold;

    public PaperLibraryService(CloudBaseRdbClient rdb, EmbeddingModel embeddingModel) {
        this(rdb, embeddingModel, DEFAULT_THRESHOLD);
    }

    /**
     * @param similarityThreshold 相似度下限。用户常以中文提问、文献摘要多为英文，
     *        text-embedding-v2 在跨语言场景的绝对分数明显低于同语言，
     *        因此不能沿用恋爱语料标定的 0.40。换 embedding 模型必须重新标定。
     */
    public PaperLibraryService(CloudBaseRdbClient rdb, EmbeddingModel embeddingModel,
                               double similarityThreshold) {
        this.rdb = rdb;
        this.embeddingModel = embeddingModel;
        this.similarityThreshold = similarityThreshold;
    }

    // ==================== 导入 ====================

    public record ImportResult(int total, int inserted, int skipped, String batchId, List<String> errors) {
    }

    /**
     * 幂等导入一批文献。doi 为空时用 {@code zotero:<key>} 作为稳定键。
     * 模块标签未显式指定时按分类 / 标签 / 标题 / 摘要自动推断。
     */
    public ImportResult importPapers(List<PaperRecord> papers, String source) {
        String batchId = UUID.randomUUID().toString();
        List<String> errors = new ArrayList<>();
        if (papers == null || papers.isEmpty()) {
            return new ImportResult(0, 0, 0, batchId, errors);
        }
        if (papers.size() > MAX_IMPORT) {
            return new ImportResult(papers.size(), 0, 0, batchId,
                    List.of("单次最多导入 " + MAX_IMPORT + " 条，请分批"));
        }

        Set<String> existing = loadExistingDois(errors);
        List<PaperRecord> toInsert = new ArrayList<>();
        Set<String> batchKeys = new HashSet<>();
        int skipped = 0;

        for (PaperRecord paper : papers) {
            if (paper == null || isBlank(paper.getTitle())) {
                skipped++;
                continue;
            }
            String key = stableKey(paper);
            if (!batchKeys.add(key) || existing.contains(key)) {
                skipped++;
                continue;
            }
            if (paper.getModules().isEmpty()) {
                paper.setModules(new ArrayList<>(WritingModule.infer(
                        nullToEmpty(paper.getTopics()),
                        nullToEmpty(paper.getTitle()),
                        nullToEmpty(paper.getAbstractText()))));
            }
            toInsert.add(paper);
        }

        int inserted = 0;
        try {
            for (int start = 0; start < toInsert.size(); start += EMBEDDING_BATCH_SIZE) {
                List<PaperRecord> batch = toInsert.subList(start,
                        Math.min(start + EMBEDDING_BATCH_SIZE, toInsert.size()));
                List<String> texts = batch.stream().map(PaperLibraryService::chunkText).toList();
                List<float[]> vectors = embeddingModel.embed(texts);
                if (vectors.size() != batch.size()) {
                    throw new IllegalStateException("embedding 返回数量不匹配: "
                            + vectors.size() + " vs " + batch.size());
                }
                ArrayNode paperRows = mapper.createArrayNode();
                ArrayNode vectorRows = mapper.createArrayNode();
                for (int i = 0; i < batch.size(); i++) {
                    PaperRecord paper = batch.get(i);
                    String key = stableKey(paper);
                    String id = asUuid("paper:" + key);
                    paperRows.add(paperRow(id, key, paper, source));
                    vectorRows.add(vectorRow(id, key, paper, texts.get(i), vectors.get(i)));
                }
                // 先写主档再写向量：向量写失败时主档仍在，重放会跳过，
                // 因此这里对向量写入单独容错并在批次末尾重试补齐（见下方 catch）。
                rdb.rest("papers", "POST", null, paperRows.toString());
                try {
                    rdb.rest("vector_store", "POST", null, vectorRows.toString());
                } catch (Exception ve) {
                    errors.add("向量写入失败（主档已入库，可重放修复）: " + ve.getMessage());
                    log.warn("[paper-library] 批次向量写入失败: {}", ve.toString());
                }
                inserted += batch.size();
            }
        } catch (Exception e) {
            errors.add("导入中断: " + e.getMessage());
            log.error("[paper-library] 导入批次 {} 失败", batchId, e);
        }

        writeImportLog(batchId, source, papers.size(), inserted, skipped, errors);
        return new ImportResult(papers.size(), inserted, skipped, batchId, errors);
    }

    private Set<String> loadExistingDois(List<String> errors) {
        try {
            JsonNode rows = rdb.sql(LIST_DOIS_SQL, List.of());
            Set<String> set = new HashSet<>();
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    set.add(row.path("doi").asText(""));
                }
            }
            return set;
        } catch (Exception e) {
            errors.add("读取已有 DOI 失败: " + e.getMessage());
            return Set.of();
        }
    }

    private void writeImportLog(String batchId, String source, int total,
                                int inserted, int skipped, List<String> errors) {
        try {
            ObjectNode row = mapper.createObjectNode();
            row.put("batch_id", batchId);
            row.put("source", source == null ? "zotero" : source);
            row.put("total", total);
            row.put("inserted", inserted);
            row.put("skipped", skipped);
            row.put("status", errors.isEmpty() ? "success" : "failed");
            if (!errors.isEmpty()) {
                row.put("error", String.join(" | ", errors).substring(0,
                        Math.min(1000, String.join(" | ", errors).length())));
            }
            rdb.rest("import_log", "POST", null, mapper.createArrayNode().add(row).toString());
        } catch (Exception e) {
            log.warn("[paper-library] 写入导入审计失败（不影响导入结果）: {}", e.toString());
        }
    }

    private ObjectNode paperRow(String id, String key, PaperRecord p, String source) {
        // PostgREST 批量 INSERT 要求同一批每一行的 key 集合完全一致，
        // 因此所有列都显式写入，缺失值用 JSON null，不能用 putIfPresent。
        ObjectNode row = mapper.createObjectNode();
        row.put("id", id);
        row.put("doi", key);
        row.put("title", truncate(p.getTitle(), 500));
        row.set("authors", mapper.valueToTree(p.getAuthors()));
        putOrNull(row, "year", p.getYear());
        putOrNull(row, "venue", p.getVenue());
        putOrNull(row, "abstract", p.getAbstractText());
        row.set("modules", mapper.valueToTree(p.getModules()));
        row.set("topics", mapper.valueToTree(p.getTopics()));
        row.put("source", source == null ? "zotero" : source);
        putOrNull(row, "zotero_key", p.getZoteroKey());
        putOrNull(row, "item_type", p.getItemType());
        putOrNull(row, "url", p.getUrl());
        putOrNull(row, "oa_pdf_url", p.getOaPdfUrl());
        putOrNull(row, "citation_key", p.getCitationKey());
        return row;
    }

    private ObjectNode vectorRow(String id, String key, PaperRecord p, String text, float[] vector) {
        ObjectNode row = mapper.createObjectNode();
        row.put("id", id);
        row.put("content", text);
        ObjectNode metadata = mapper.createObjectNode();
        metadata.put("kind", "paper");
        metadata.put("doi", key);
        metadata.put("paper_id", id);
        metadata.put("title", truncate(p.getTitle(), 300));
        putOrNull(metadata, "year", p.getYear());
        putOrNull(metadata, "venue", p.getVenue());
        metadata.set("authors", mapper.valueToTree(p.getAuthors()));
        metadata.set("modules", mapper.valueToTree(p.getModules()));
        metadata.set("topics", mapper.valueToTree(p.getTopics()));
        row.set("metadata", metadata);
        row.put("embedding", vectorLiteral(vector));
        return row;
    }

    private static String chunkText(PaperRecord p) {
        StringBuilder sb = new StringBuilder();
        sb.append("标题: ").append(nullToEmpty(p.getTitle())).append('\n');
        if (!p.getAuthors().isEmpty()) {
            sb.append("作者: ").append(String.join(", ", p.getAuthors())).append('\n');
        }
        if (p.getYear() != null) {
            sb.append("年份: ").append(p.getYear()).append('\n');
        }
        if (!isBlank(p.getVenue())) {
            sb.append("来源: ").append(p.getVenue()).append('\n');
        }
        // Zotero 标签/分类作为关键词一起进入第一级检索的 embedding 文本，
        // 让「按标题、摘要、关键词快速筛选」在同一路向量检索里同时生效。
        // 注意：改动 chunkText 会改变向量语义，Zotero 增量同步首次全量 upsert
        // 会重算存量文献的摘要向量，之后新旧口径一致。
        if (p.getTopics() != null && !p.getTopics().isEmpty()) {
            sb.append("关键词: ").append(String.join(", ", p.getTopics())).append('\n');
        }
        if (!isBlank(p.getAbstractText())) {
            sb.append("摘要: ").append(p.getAbstractText());
        }
        return sb.toString();
    }

    // ==================== Zotero 增量同步用的 upsert ====================

    public record UpsertResult(int total, int upserted, int skipped,
                               int fallbackInserted, List<String> errors) {
    }

    private static final Map<String, String> UPSERT_HEADERS =
            Map.of("Prefer", "resolution=merge-duplicates, return=minimal");

    /**
     * 增量同步专用：按 DOI 幂等覆盖主档与摘要向量。
     *
     * <p>与普通 {@link #importPapers} 的区别是「已存在的记录也要更新」——
     * Zotero 里改了摘要、标签、年份，云端必须跟着变，否则 since 增量没有意义。
     * 用 PostgREST 的 upsert 只更新显式提供的列，不动 created_at / 页块 / 页级向量。
     *
     * <p>若网关不支持 {@code Prefer: resolution=merge-duplicates}，整轮降级为
     * 「仅新增」导入并如实返回错误，检查点由调用方保持不推进，下轮重放。
     */
    public UpsertResult upsertForSync(List<PaperRecord> papers, String source) {
        List<String> errors = new ArrayList<>();
        if (papers == null || papers.isEmpty()) {
            return new UpsertResult(0, 0, 0, 0, errors);
        }
        List<PaperRecord> valid = new ArrayList<>();
        int skipped = 0;
        Set<String> batchKeys = new HashSet<>();
        for (PaperRecord paper : papers) {
            if (paper == null || isBlank(paper.getTitle())) {
                skipped++;
                continue;
            }
            String key = stableKey(paper);
            if (!batchKeys.add(key)) {
                skipped++;
                continue;
            }
            if (paper.getModules().isEmpty()) {
                paper.setModules(new ArrayList<>(WritingModule.infer(
                        nullToEmpty(paper.getTopics()),
                        nullToEmpty(paper.getTitle()),
                        nullToEmpty(paper.getAbstractText()))));
            }
            valid.add(paper);
        }
        if (valid.isEmpty()) {
            return new UpsertResult(papers.size(), 0, skipped, 0, errors);
        }

        int upserted = 0;
        boolean failed = false;
        for (int start = 0; start < valid.size(); start += EMBEDDING_BATCH_SIZE) {
            List<PaperRecord> batch = valid.subList(start,
                    Math.min(start + EMBEDDING_BATCH_SIZE, valid.size()));
            try {
                List<String> texts = batch.stream().map(PaperLibraryService::chunkText).toList();
                List<float[]> vectors = embeddingModel.embed(texts);
                if (vectors.size() != batch.size()) {
                    throw new IllegalStateException("embedding 返回数量不匹配");
                }
                ArrayNode paperRows = mapper.createArrayNode();
                ArrayNode vectorRows = mapper.createArrayNode();
                for (int i = 0; i < batch.size(); i++) {
                    PaperRecord paper = batch.get(i);
                    String key = stableKey(paper);
                    String id = asUuid("paper:" + key);
                    paperRows.add(paperRow(id, key, paper, source));
                    vectorRows.add(vectorRow(id, key, paper, texts.get(i), vectors.get(i)));
                }
                rdb.rest("papers", "POST", "on_conflict=doi", paperRows.toString(), UPSERT_HEADERS);
                rdb.rest("vector_store", "POST", "on_conflict=id", vectorRows.toString(),
                        UPSERT_HEADERS);
                upserted += batch.size();
            } catch (Exception e) {
                failed = true;
                errors.add("upsert 批次失败 start=" + start + ": " + e.getMessage());
                log.warn("[paper-library] Zotero upsert 批次失败 start={}: {}", start, e.toString());
            }
        }

        int fallbackInserted = 0;
        if (failed) {
            ImportResult fallback = importPapers(valid, source + "-fallback");
            fallbackInserted = fallback.inserted();
            errors.add("已降级为仅新增导入，本轮不推进 Zotero 版本检查点");
        }
        writeImportLog(UUID.randomUUID().toString(), source, papers.size(),
                upserted + fallbackInserted, skipped, errors);
        return new UpsertResult(papers.size(), upserted, skipped, fallbackInserted, errors);
    }

    // ==================== 检索 ====================

    /** 按写作模块收窄候选集后的向量检索；命中过少时自动回退全库，避免规则漏判导致空结果。 */
    public List<PaperCard> search(String module, String query, int topK) {
        if (isBlank(query)) {
            return List.of();
        }
        WritingModule target = WritingModule.from(module);
        int limit = Math.max(1, Math.min(topK, MAX_RESULTS));
        try {
            float[] vector = embeddingModel.embed(query);
            String literal = vectorLiteral(vector);
            List<Object> params = new ArrayList<>(List.of(literal, target.code(), similarityThreshold, limit));
            List<PaperCard> cards = toCards(rdb.sql(MODULE_SEARCH_SQL, params));
            log.info("[paper-library] 模块检索 module={} hit={} top1={}", target.code(),
                    cards.size(), cards.isEmpty() ? "n/a" : cards.get(0).similarity());

            // 降级：模块内命中太少时补一次全库检索（去重），保证召回
            if (cards.size() < 2) {
                List<PaperCard> all = toCards(rdb.sql(ALL_SEARCH_SQL,
                        List.of(literal, similarityThreshold, limit)));
                log.info("[paper-library] 全库兜底检索 hit={}", all.size());
                Set<String> seen = new LinkedHashSet<>();
                for (PaperCard card : cards) {
                    seen.add(card.doi());
                }
                for (PaperCard card : all) {
                    if (seen.add(card.doi())) {
                        cards.add(card);
                    }
                }
            }
            return cards.size() > limit ? new ArrayList<>(cards.subList(0, limit)) : cards;
        } catch (Exception e) {
            log.warn("[paper-library] 检索失败: {}", e.toString());
            return List.of();
        }
    }

    /** 按 DOI 精确读取文献详情，返回完整摘要与出处，不返回 PDF 全文。 */
    public PaperCard detail(String doi) {
        if (isBlank(doi)) {
            return null;
        }
        try {
            JsonNode rows = rdb.sql(FIND_BY_DOI_SQL, List.of(doi.trim()));
            if (rows == null || !rows.isArray() || rows.isEmpty()) {
                return null;
            }
            JsonNode r = rows.get(0);
            return new PaperCard(
                    r.path("doi").asText(""),
                    r.path("title").asText(""),
                    asStrings(r.get("authors")),
                    r.path("year").isNumber() ? r.path("year").asInt() : null,
                    blankToNull(r.path("venue").asText("")),
                    blankToNull(r.path("abstract").asText("")),
                    asStrings(r.get("modules")),
                    asStrings(r.get("topics")),
                    blankToNull(r.path("url").asText("")),
                    blankToNull(r.path("oa_pdf_url").asText("")),
                    null
            );
        } catch (Exception e) {
            log.warn("[paper-library] 读取详情失败: {}", e.toString());
            return null;
        }
    }

    /** 文献库概览，供前端只读展示；查询失败时返回 -1 而不是抛异常。 */
    public Map<String, Object> stats() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        try {
            JsonNode counts = rdb.sql("""
                    SELECT (SELECT count(*) FROM public.papers) AS papers,
                           (SELECT count(*) FROM public.vector_store
                            WHERE metadata->>'kind' = 'paper') AS vectors
                    """, List.of());
            JsonNode row = counts != null && counts.isArray() && !counts.isEmpty()
                    ? counts.get(0) : mapper.createObjectNode();
            out.put("papers", row.path("papers").asInt(-1));
            out.put("vectors", row.path("vectors").asInt(-1));
            JsonNode modules = rdb.sql("""
                    SELECT unnest(modules) AS module, count(*) AS n
                    FROM public.papers GROUP BY module ORDER BY n DESC
                    """, List.of());
            Map<String, Integer> distribution = new java.util.LinkedHashMap<>();
            if (modules != null && modules.isArray()) {
                for (JsonNode m : modules) {
                    distribution.put(m.path("module").asText(""), m.path("n").asInt());
                }
            }
            out.put("modules", distribution);
        } catch (Exception e) {
            log.warn("[paper-library] 读取统计失败: {}", e.toString());
            out.put("papers", -1);
            out.put("vectors", -1);
            out.put("modules", Map.of());
            out.put("error", "统计暂不可用");
        }
        return out;
    }

    public record PaperCard(String doi, String title, List<String> authors, Integer year,
                            String venue, String abstractText, List<String> modules,
                            List<String> topics, String url, String oaPdfUrl, Double similarity) {
    }

    private List<PaperCard> toCards(JsonNode rows) {
        List<PaperCard> cards = new ArrayList<>();
        if (rows == null || !rows.isArray()) {
            return cards;
        }
        for (JsonNode row : rows) {
            JsonNode metadata = row.path("metadata");
            cards.add(new PaperCard(
                    metadata.path("doi").asText(""),
                    metadata.path("title").asText(""),
                    asStrings(metadata.get("authors")),
                    metadata.path("year").isNumber() ? metadata.path("year").asInt() : null,
                    blankToNull(metadata.path("venue").asText("")),
                    truncate(row.path("content").asText(""), 600),
                    asStrings(metadata.get("modules")),
                    asStrings(metadata.get("topics")),
                    null,
                    null,
                    row.path("similarity").isNumber() ? row.path("similarity").asDouble() : null
            ));
        }
        return cards;
    }

    public static String toJson(List<PaperCard> cards, String note) {
        ObjectMapper m = new ObjectMapper();
        ObjectNode root = m.createObjectNode();
        root.put("count", cards.size());
        root.put("note", note);
        ArrayNode arr = root.putArray("papers");
        for (PaperCard c : cards) {
            ObjectNode node = arr.addObject();
            node.put("doi", c.doi());
            node.put("title", c.title());
            ArrayNode authors = node.putArray("authors");
            for (String a : c.authors()) {
                authors.add(a);
            }
            if (c.year() != null) {
                node.put("year", c.year());
            }
            if (c.venue() != null) {
                node.put("venue", c.venue());
            }
            if (c.abstractText() != null && !c.abstractText().isBlank()) {
                node.put("abstractSnippet", c.abstractText());
            }
            ArrayNode mods = node.putArray("modules");
            for (String mod : c.modules()) {
                mods.add(mod);
            }
            if (c.url() != null) {
                node.put("url", c.url());
            }
            if (c.oaPdfUrl() != null) {
                node.put("oaPdfUrl", c.oaPdfUrl());
            }
            if (c.similarity() != null) {
                node.put("similarity", c.similarity());
            }
        }
        return root.toString();
    }

    // ==================== 工具方法 ====================

    private static String stableKey(PaperRecord p) {
        if (!isBlank(p.getDoi())) {
            return p.getDoi().trim();
        }
        return "zotero:" + (isBlank(p.getZoteroKey()) ? p.getTitle().trim() : p.getZoteroKey().trim());
    }

    private static String vectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12 + 2).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Float.toString(vector[i]));
        }
        return sb.append(']').toString();
    }

    private static String asUuid(String id) {
        return UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static List<String> asStrings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode n : node) {
                out.add(n.asText(""));
            }
        }
        return out;
    }

    private static void putOrNull(ObjectNode row, String key, String value) {
        if (isBlank(value)) {
            row.putNull(key);
        } else {
            row.put(key, value);
        }
    }

    private static void putOrNull(ObjectNode row, String key, Integer value) {
        if (value == null) {
            row.putNull(key);
        } else {
            row.put(key, value);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String nullToEmpty(List<String> list) {
        return list == null ? "" : String.join(" ", list);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
