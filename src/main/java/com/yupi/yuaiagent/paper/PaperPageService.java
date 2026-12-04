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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PDF 全文页级向量库：把「引用」从论文级推进到页码级。
 *
 * <p>两级检索分工：{@link PaperLibraryService} 用摘要向量找出「哪几篇文献相关」，
 * 本服务用页级向量找出「具体在第几页」，检索结果带 PDF 物理页码与原文片段。
 * 页码随后由服务端确定性注入引用卡片 / BibTeX / Markdown，不让模型自己写页码。
 *
 * <p>复用已有的 {@code public.vector_store}（含 pgvector HNSW 索引），
 * 以 {@code metadata.kind = 'paper_page'} 与摘要切片、恋爱语料隔离；
 * 写入走 PostgREST，检索走 exec-pgsql 参数化 SQL。不新建业务表，
 * 避免个人版 PG 共享集群上多一张需要授权的表。
 *
 * <p>可靠性：幂等键 = lower(doi) + page + chunkIndex；每 10 条一批 embedding + 写入，
 * 单批失败只记错误不中断整次导入，可用同一批数据重放。
 */
public class PaperPageService {

    private static final Logger log = LoggerFactory.getLogger(PaperPageService.class);

    public static final String KIND = "paper_page";

    private static final int EMBEDDING_BATCH_SIZE = 10;
    private static final int MAX_IMPORT = 100;
    private static final int MAX_RESULTS = 10;
    private static final int MAX_TEXT_CHARS = 2200;
    private static final int MAX_SNIPPET_CHARS = 700;
    private static final double DEFAULT_THRESHOLD = 0.10;

    /** 同一批内只查涉及的 DOI，避免把整张向量表拉回本地。 */
    private static final String EXISTING_KEYS_SQL = """
            SELECT lower(metadata->>'doi') AS doi,
                   (metadata->>'page')::int AS page,
                   (metadata->>'chunk_index')::int AS chunk_index
            FROM public.vector_store
            WHERE metadata->>'kind' = 'paper_page'
              AND lower(metadata->>'doi') IN (%s)
            """;

    /** 页块继承主档的模块标签 / 元数据，保证模块过滤与主档一致，ETL 不需要知道业务规则。 */
    private static final String PAPER_META_SQL = """
            SELECT doi, title, authors, year, venue, modules, topics
            FROM public.papers WHERE lower(doi) IN (%s)
            """;

    /**
     * 三级检索的最后一级：$6 是修辞功能（move）。存量页块在回填前没有 moves 字段，
     * 因此 SQL 允许未打标的行通过，再由 Java 用同一套规则对片段实时派生并二次过滤，
     * 保证「回填前能用、回填后能下推」平滑过渡。
     */
    private static final String SEARCH_SQL = """
            SELECT id::text AS id, content, metadata,
                   1 - (embedding <=> $1::vector) AS similarity
            FROM public.vector_store
            WHERE metadata->>'kind' = 'paper_page'
              AND ($2::text = 'general' OR (metadata::jsonb->'modules') ? $2::text)
              AND ($3::text = '' OR lower(metadata->>'doi') = $3::text)
              AND 1 - (embedding <=> $1::vector) >= $4
              AND ($6::text = '' OR (metadata::jsonb->'moves') ? $6::text
                   OR NOT (metadata::jsonb ? 'moves'))
            ORDER BY embedding <=> $1::vector
            LIMIT $5
            """;

    /** 回填只改 metadata.moves，绝不重算 embedding、不碰 content。 */
    /**
     * 只取「规则版本不一致」的页块：规则迭代时改 WritingMove.RULES_VERSION 即可
     * 自动全量重标，不需要手工清库；同版本号的行不会被重复处理，接口可安全重放。
     */
    private static final String UNTAGGED_SQL = """
            SELECT id::text AS id, content, metadata
            FROM public.vector_store
            WHERE metadata->>'kind' = 'paper_page'
              AND (metadata->>'moves_version') IS DISTINCT FROM $2::text
            ORDER BY (metadata->>'doi'), (metadata->>'page')::int,
                     (metadata->>'chunk_index')::int
            LIMIT $1
            """;

    /** 与 stats() 用同一套 FILTER 写法：SQL 网关对纯 count 的 ? 操作符处理不稳定。 */
    private static final String UNTAGGED_COUNT_SQL = """
            SELECT count(*) AS chunks,
                   count(*) FILTER (WHERE (metadata->>'moves_version') = $1::text) AS moves_tagged
            FROM public.vector_store
            WHERE (metadata->>'kind') = 'paper_page'
            """;

    private static final String READ_PAGES_SQL = """
            SELECT content, metadata
            FROM public.vector_store
            WHERE metadata->>'kind' = 'paper_page'
              AND lower(metadata->>'doi') = $1::text
              AND ($2::int = 0 OR (metadata->>'page')::int = $2::int)
            ORDER BY (metadata->>'page')::int, (metadata->>'chunk_index')::int
            LIMIT $3
            """;

    private static final String STATS_SQL = """
            SELECT count(*) AS chunks,
                   count(DISTINCT lower(metadata->>'doi')) AS papers,
                   count(DISTINCT lower(metadata->>'doi') || '#' || (metadata->>'page')) AS pages,
                   count(*) FILTER (WHERE (metadata->>'moves_version') = $1::text) AS moves_tagged
            FROM public.vector_store
            WHERE (metadata->>'kind') = 'paper_page'
            """;

    private final CloudBaseRdbClient rdb;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper mapper = new ObjectMapper();
    private final double similarityThreshold;

    public PaperPageService(CloudBaseRdbClient rdb, EmbeddingModel embeddingModel) {
        this(rdb, embeddingModel, DEFAULT_THRESHOLD);
    }

    public PaperPageService(CloudBaseRdbClient rdb, EmbeddingModel embeddingModel,
                            double similarityThreshold) {
        this.rdb = rdb;
        this.embeddingModel = embeddingModel;
        this.similarityThreshold = similarityThreshold;
    }

    // ==================== 灌库 ====================

    public record ImportResult(int total, int inserted, int skipped,
                               String batchId, List<String> errors) {
    }

    /**
     * 幂等导入页块。缺失字段、超长文本、无法关联主档的记录直接跳过并计数，
     * 不因单条脏数据让整批失败。
     */
    public ImportResult importPages(List<PaperPageRecord> pages, String source) {
        String batchId = UUID.randomUUID().toString();
        List<String> errors = new ArrayList<>();
        if (pages == null || pages.isEmpty()) {
            return new ImportResult(0, 0, 0, batchId, errors);
        }
        if (pages.size() > MAX_IMPORT) {
            return new ImportResult(pages.size(), 0, 0, batchId,
                    List.of("单次最多导入 " + MAX_IMPORT + " 个页块，请分批"));
        }

        List<PaperPageRecord> valid = new ArrayList<>();
        Set<String> dois = new LinkedHashSet<>();
        int skipped = 0;
        for (PaperPageRecord p : pages) {
            if (p == null || isBlank(p.doi()) || p.page() == null || p.page() < 1
                    || p.chunkIndex() == null || p.chunkIndex() < 0 || isBlank(p.text())) {
                skipped++;
                continue;
            }
            valid.add(p);
            dois.add(p.doi().trim().toLowerCase(Locale.ROOT));
        }
        if (valid.isEmpty()) {
            return new ImportResult(pages.size(), 0, skipped, batchId, errors);
        }

        Map<String, JsonNode> metadataByDoi = loadPaperMetadata(dois, errors);
        Set<String> existing = loadExistingKeys(dois, errors);
        List<PaperPageRecord> toInsert = new ArrayList<>();
        Set<String> batchKeys = new HashSet<>();
        for (PaperPageRecord p : valid) {
            String key = stableKey(p);
            if (!batchKeys.add(key) || existing.contains(key)) {
                skipped++;
                continue;
            }
            if (!metadataByDoi.containsKey(keyOf(p))) {
                // 没有主档的页块无法被引用校验通过，属于孤儿数据
                skipped++;
                continue;
            }
            toInsert.add(p);
        }

        int inserted = 0;
        for (int start = 0; start < toInsert.size(); start += EMBEDDING_BATCH_SIZE) {
            List<PaperPageRecord> batch = toInsert.subList(start,
                    Math.min(start + EMBEDDING_BATCH_SIZE, toInsert.size()));
            try {
                List<String> texts = batch.stream().map(this::embeddingText).toList();
                List<float[]> vectors = embeddingModel.embed(texts);
                if (vectors.size() != batch.size()) {
                    throw new IllegalStateException("embedding 返回数量不匹配: "
                            + vectors.size() + " vs " + batch.size());
                }
                ArrayNode rows = mapper.createArrayNode();
                for (int i = 0; i < batch.size(); i++) {
                    PaperPageRecord p = batch.get(i);
                    rows.add(vectorRow(p, metadataByDoi.get(keyOf(p)), vectors.get(i)));
                }
                rdb.rest("vector_store", "POST", null, rows.toString());
                inserted += batch.size();
            } catch (Exception e) {
                errors.add("页块批次写入失败（可重放）: " + e.getMessage());
                log.warn("[paper-pages] 批次写入失败 start={}: {}", start, e.toString());
            }
        }
        writeImportLog(batchId, source, pages.size(), inserted, skipped, errors);
        log.info("[paper-pages] 导入批次 {} total={} inserted={} skipped={} errors={}",
                batchId, pages.size(), inserted, skipped, errors.size());
        return new ImportResult(pages.size(), inserted, skipped, batchId, errors);
    }

    private Map<String, JsonNode> loadPaperMetadata(Set<String> dois, List<String> errors) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (dois.isEmpty()) {
            return out;
        }
        try {
            JsonNode rows = rdb.sql(String.format(PAPER_META_SQL, placeholders(dois.size())),
                    new ArrayList<Object>(dois));
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    out.put(row.path("doi").asText("").toLowerCase(Locale.ROOT), row);
                }
            }
        } catch (Exception e) {
            errors.add("读取文献主档失败: " + e.getMessage());
        }
        return out;
    }

    private Set<String> loadExistingKeys(Set<String> dois, List<String> errors) {
        Set<String> out = new HashSet<>();
        if (dois.isEmpty()) {
            return out;
        }
        try {
            JsonNode rows = rdb.sql(String.format(EXISTING_KEYS_SQL, placeholders(dois.size())),
                    new ArrayList<Object>(dois));
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    out.add(row.path("doi").asText("").toLowerCase(Locale.ROOT) + "|"
                            + row.path("page").asInt() + "|" + row.path("chunk_index").asInt());
                }
            }
        } catch (Exception e) {
            errors.add("读取已有页块失败: " + e.getMessage());
        }
        return out;
    }

    private void writeImportLog(String batchId, String source, int total,
                                int inserted, int skipped, List<String> errors) {
        try {
            ObjectNode row = mapper.createObjectNode();
            row.put("batch_id", batchId);
            row.put("source", source == null ? "zotero-pdf" : source);
            row.put("total", total);
            row.put("inserted", inserted);
            row.put("skipped", skipped);
            row.put("status", errors.isEmpty() ? "success" : "failed");
            if (!errors.isEmpty()) {
                String joined = String.join(" | ", errors);
                row.put("error", joined.substring(0, Math.min(1000, joined.length())));
            }
            rdb.rest("import_log", "POST", null, mapper.createArrayNode().add(row).toString());
        } catch (Exception e) {
            log.warn("[paper-pages] 写入导入审计失败（不影响导入结果）: {}", e.toString());
        }
    }

    private ObjectNode vectorRow(PaperPageRecord p, JsonNode paperMeta, float[] vector) {
        ObjectNode row = mapper.createObjectNode();
        row.put("id", asUuid("page:" + stableKey(p)));
        row.put("content", truncate(p.text(), MAX_TEXT_CHARS));
        ObjectNode metadata = mapper.createObjectNode();
        metadata.put("kind", KIND);
        metadata.put("doi", p.doi().trim());
        String title = paperMeta != null && !isBlank(paperMeta.path("title").asText(""))
                ? paperMeta.path("title").asText("") : nullToEmpty(p.title());
        metadata.put("title", truncate(title, 300));
        metadata.put("page", p.page());
        metadata.put("chunk_index", p.chunkIndex());
        // 修辞功能标签在灌库时一次性推断，后续按 move 检索可直接下推到 SQL；
        // 存量页块由 backfillMoves 用同一套规则补齐。
        metadata.set("moves", mapper.valueToTree(WritingMove.inferList(p.text())));
        metadata.put("moves_version", WritingMove.RULES_VERSION);
        if (paperMeta != null) {
            putOrNull(metadata, "year", paperMeta.path("year").isNumber()
                    ? paperMeta.path("year").asInt() : null);
            putOrNull(metadata, "venue", blankToNull(paperMeta.path("venue").asText("")));
            metadata.set("authors", paperMeta.has("authors")
                    ? paperMeta.get("authors") : mapper.createArrayNode());
            metadata.set("modules", paperMeta.has("modules")
                    ? paperMeta.get("modules") : mapper.createArrayNode());
            metadata.set("topics", paperMeta.has("topics")
                    ? paperMeta.get("topics") : mapper.createArrayNode());
        } else {
            putOrNull(metadata, "year", (Integer) null);
            putOrNull(metadata, "venue", (String) null);
            metadata.set("authors", mapper.createArrayNode());
            metadata.set("modules", mapper.createArrayNode());
            metadata.set("topics", mapper.createArrayNode());
        }
        row.set("metadata", metadata);
        row.put("embedding", vectorLiteral(vector));
        return row;
    }

    /** 标题 + 页文本一起 embedding，让检索同时受主题词与原文内容影响。 */
    private String embeddingText(PaperPageRecord p) {
        String title = nullToEmpty(p.title());
        String text = truncate(p.text(), MAX_TEXT_CHARS);
        return title.isBlank() ? text : title + "\n" + text;
    }

    // ==================== 检索 ====================

    public record Evidence(String doi, String title, int page, int chunkIndex,
                           String snippet, Double similarity, List<String> modules,
                           List<String> moves) {
        /** 兼容既有调用方与单元测试：未打标时 moves 为空列表。 */
        public Evidence(String doi, String title, int page, int chunkIndex,
                        String snippet, Double similarity, List<String> modules) {
            this(doi, title, page, chunkIndex, snippet, similarity, modules, List.of());
        }
    }

    /** 不限定修辞功能的页级证据检索，保持原有行为。 */
    public List<Evidence> searchEvidence(String module, String query, int topK, String doiFilter) {
        return searchEvidence(module, null, query, topK, doiFilter);
    }

    /**
     * 三级检索：写作模块收窄 → 向量召回 PDF 页块 → 修辞功能过滤。
     *
     * @param move 修辞功能码（gap / contribution / method / comparison / result /
     *             limitation / hedging）；null 或 general 表示不过滤
     */
    public List<Evidence> searchEvidence(String module, String move, String query,
                                         int topK, String doiFilter) {
        if (isBlank(query)) {
            return List.of();
        }
        WritingModule target = WritingModule.from(module);
        WritingMove targetMove = WritingMove.from(move);
        String moveCode = targetMove.isSpecific() ? targetMove.code() : "";
        int limit = Math.max(1, Math.min(topK, MAX_RESULTS));
        String doi = doiFilter == null ? "" : doiFilter.trim();
        try {
            float[] vector = embeddingModel.embed(query);
            String literal = vectorLiteral(vector);
            List<Object> params = List.of(literal, target.code(),
                    doi.toLowerCase(Locale.ROOT), similarityThreshold, limit, moveCode);
            List<Evidence> result = new ArrayList<>(
                    toEvidence(rdb.sql(SEARCH_SQL, params), targetMove));
            log.info("[paper-pages] 页级检索 module={} move={} doi={} hit={} top1={}",
                    target.code(), moveCode.isEmpty() ? "*" : moveCode,
                    doi.isEmpty() ? "*" : doi, result.size(),
                    result.isEmpty() ? "n/a" : result.get(0).similarity());

            // 与摘要层一致：模块标签是规则推断的，可能漏判。命中太少时回退全库补检并按
            // (doi,page,chunkIndex) 去重，保证「按模块写草稿」仍能拿到页码级证据。
            if (result.size() < 2 && !"general".equals(target.code())) {
                List<Object> fallbackParams = List.of(literal, "general",
                        doi.toLowerCase(Locale.ROOT), similarityThreshold, limit, moveCode);
                List<Evidence> fallback = toEvidence(rdb.sql(SEARCH_SQL, fallbackParams), targetMove);
                Set<String> seen = new HashSet<>();
                for (Evidence e : result) {
                    seen.add(evidenceKey(e));
                }
                for (Evidence e : fallback) {
                    if (result.size() >= limit) {
                        break;
                    }
                    if (seen.add(evidenceKey(e))) {
                        result.add(e);
                    }
                }
                log.info("[paper-pages] 全库兜底检索 hit={} 合并后={}", fallback.size(), result.size());
            }
            return result.size() > limit ? new ArrayList<>(result.subList(0, limit)) : result;
        } catch (Exception e) {
            log.warn("[paper-pages] 页级检索失败: {}", e.toString());
            return List.of();
        }
    }

    /** 按 DOI 读取原文片段；page=0 表示读全部页（受 limit 限制），用于「读某篇论文的第 N 页」。 */
    public List<Evidence> readPages(String doi, int page, int limit) {
        if (isBlank(doi)) {
            return List.of();
        }
        int safePage = Math.max(0, page);
        int safeLimit = Math.max(1, Math.min(limit, MAX_RESULTS));
        try {
            JsonNode rows = rdb.sql(READ_PAGES_SQL,
                    List.of(doi.trim().toLowerCase(Locale.ROOT), safePage, safeLimit));
            List<Evidence> out = new ArrayList<>();
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    JsonNode m = row.path("metadata");
                    String content = row.path("content").asText("");
                    List<String> moves = asStrings(m.get("moves"));
                    out.add(new Evidence(
                            m.path("doi").asText(""),
                            m.path("title").asText(""),
                            m.path("page").asInt(0),
                            m.path("chunk_index").asInt(0),
                            truncate(content, MAX_SNIPPET_CHARS),
                            null,
                            asStrings(m.get("modules")),
                            moves.isEmpty() ? WritingMove.inferList(content) : moves));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[paper-pages] 读取原文片段失败: {}", e.toString());
            return List.of();
        }
    }

    /** 全文索引覆盖情况，供前端展示与运维核对；查询失败返回 -1 而不是抛异常。 */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode rows = rdb.sql(STATS_SQL, List.of(WritingMove.RULES_VERSION));
            JsonNode row = rows != null && rows.isArray() && !rows.isEmpty()
                    ? rows.get(0) : mapper.createObjectNode();
            out.put("chunks", row.path("chunks").asInt(-1));
            out.put("papers", row.path("papers").asInt(-1));
            out.put("pages", row.path("pages").asInt(-1));
            out.put("movesTagged", row.path("moves_tagged").asInt(-1));
        } catch (Exception e) {
            log.warn("[paper-pages] 读取页级统计失败: {}", e.toString());
            out.put("chunks", -1);
            out.put("papers", -1);
            out.put("pages", -1);
            out.put("movesTagged", -1);
            out.put("error", "页级索引统计暂不可用");
        }
        return out;
    }

    // ==================== 修辞功能标签回填 ====================

    public record BackfillResult(int scanned, int updated, int remaining,
                                 String strategy, List<String> errors) {
    }

    /**
     * 给存量页块补齐 moves 标签：复用已灌入的 content，只改 metadata 一列。
     *
     * <p>不重新 embedding、不改 content、不改 id，因此 3413 个页块的向量与页码引用
     * 完全不变。优先用 PostgREST 批量 upsert（一次请求更新一批）；若网关不支持
     * {@code Prefer: resolution=merge-duplicates}，自动降级为逐行 PATCH。
     * 接口可反复调用，每次只处理尚未打标的行，直到 remaining=0。
     */
    public BackfillResult backfillMoves(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 300));
        List<String> errors = new ArrayList<>();
        JsonNode rows;
        try {
            rows = rdb.sql(UNTAGGED_SQL, List.of(safeLimit, WritingMove.RULES_VERSION));
        } catch (Exception e) {
            return new BackfillResult(0, 0, -1, "unavailable",
                    List.of("读取未打标页块失败: " + e.getMessage()));
        }
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            return new BackfillResult(0, 0, 0, "noop", errors);
        }

        ArrayNode patchRows = mapper.createArrayNode();
        List<Map.Entry<String, String>> singlePatches = new ArrayList<>();
        for (JsonNode row : rows) {
            String id = row.path("id").asText("");
            JsonNode metadata = row.path("metadata");
            if (id.isBlank() || !metadata.isObject()) {
                errors.add("跳过无效行: " + id);
                continue;
            }
            ObjectNode updated = ((ObjectNode) metadata).deepCopy();
            updated.set("moves", mapper.valueToTree(
                    WritingMove.inferList(row.path("content").asText(""))));
            updated.put("moves_version", WritingMove.RULES_VERSION);
            ObjectNode patch = mapper.createObjectNode();
            patch.put("id", id);
            patch.set("metadata", updated);
            patchRows.add(patch);
            singlePatches.add(Map.entry(id, updated.toString()));
        }

        String strategy = "upsert-batch";
        int updated = 0;
        try {
            rdb.rest("vector_store", "POST", "on_conflict=id", patchRows.toString(),
                    Map.of("Prefer", "resolution=merge-duplicates, return=minimal"));
            updated = patchRows.size();
        } catch (Exception e) {
            log.warn("[paper-pages] 批量 upsert 回填失败，降级逐行 PATCH: {}", e.toString());
            strategy = "patch-per-row";
            errors.add("批量 upsert 不可用，已降级逐行 PATCH: " + e.getMessage());
            updated = 0;
            for (Map.Entry<String, String> entry : singlePatches) {
                try {
                    ObjectNode body = mapper.createObjectNode();
                    body.set("metadata", mapper.readTree(entry.getValue()));
                    rdb.rest("vector_store", "PATCH",
                            CloudBaseRdbClient.eq("id", entry.getKey()), body.toString());
                    updated++;
                } catch (Exception patchError) {
                    errors.add("PATCH " + entry.getKey() + " 失败: " + patchError.getMessage());
                }
            }
        }

        int remaining = -1;
        try {
            JsonNode count = rdb.sql(UNTAGGED_COUNT_SQL, List.of(WritingMove.RULES_VERSION));
            if (count != null && count.isArray() && !count.isEmpty()) {
                int chunks = count.get(0).path("chunks").asInt(-1);
                int tagged = count.get(0).path("moves_tagged").asInt(-1);
                if (chunks >= 0 && tagged >= 0) {
                    remaining = chunks - tagged;
                }
            }
        } catch (Exception e) {
            errors.add("统计剩余未打标页块失败: " + e.getMessage());
        }
        if (remaining < 0 && patchRows.size() < safeLimit) {
            // 本轮没取满一页，说明未打标的行已全部处理完；
            // 统计查询在个别网关响应格式下可能解析失败，用这个信号兜底。
            remaining = 0;
        }
        log.info("[paper-pages] move 回填 scanned={} updated={} remaining={} strategy={}",
                patchRows.size(), updated, remaining, strategy);
        return new BackfillResult(patchRows.size(), updated, remaining, strategy, errors);
    }

    /** 把证据按 DOI 聚合成页码集合，交给 CitationVerifier 确定性注入引用。 */
    public static Map<String, Set<Integer>> pageHints(List<Evidence> evidences) {
        Map<String, Set<Integer>> hints = new LinkedHashMap<>();
        if (evidences == null) {
            return hints;
        }
        for (Evidence e : evidences) {
            if (e == null || isBlank(e.doi()) || e.page() < 1) {
                continue;
            }
            hints.computeIfAbsent(e.doi().trim().toLowerCase(Locale.ROOT),
                    k -> new LinkedHashSet<>()).add(e.page());
        }
        return hints;
    }

    /** 工具输出：文献卡片 + 页码 + 原文片段，明确提示页码来自 PDF 物理页。 */
    public static String toJson(List<Evidence> evidences, String note) {
        ObjectNode root = mapperStatic().createObjectNode();
        root.put("count", evidences == null ? 0 : evidences.size());
        root.put("note", note);
        ArrayNode arr = root.putArray("evidence");
        if (evidences != null) {
            for (Evidence e : evidences) {
                ObjectNode node = arr.addObject();
                node.put("doi", e.doi());
                node.put("title", e.title());
                node.put("page", e.page());
                node.put("chunkIndex", e.chunkIndex());
                node.put("snippet", e.snippet());
                ArrayNode moves = node.putArray("moves");
                if (e.moves() != null) {
                    e.moves().forEach(moves::add);
                }
                if (e.similarity() != null) {
                    node.put("similarity", e.similarity());
                }
            }
        }
        return root.toString();
    }

    private static String evidenceKey(Evidence e) {
        return (e.doi() == null ? "" : e.doi().toLowerCase(Locale.ROOT))
                + "|" + e.page() + "|" + e.chunkIndex();
    }

    private List<Evidence> toEvidence(JsonNode rows) {
        return toEvidence(rows, null);
    }

    /**
     * 未回填的存量页块在这里用同一套规则实时派生 moves，并按目标修辞动作二次过滤；
     * 回填完成后 SQL 已能下推，这一步退化为纯读取，语义保持一致。
     */
    private List<Evidence> toEvidence(JsonNode rows, WritingMove move) {
        List<Evidence> out = new ArrayList<>();
        if (rows == null || !rows.isArray()) {
            return out;
        }
        for (JsonNode row : rows) {
            JsonNode m = row.path("metadata");
            String content = row.path("content").asText("");
            List<String> moves = asStrings(m.get("moves"));
            if (moves.isEmpty()) {
                moves = WritingMove.inferList(content);
            }
            if (move != null && move.isSpecific() && !moves.contains(move.code())) {
                continue;
            }
            out.add(new Evidence(
                    m.path("doi").asText(""),
                    m.path("title").asText(""),
                    m.path("page").asInt(0),
                    m.path("chunk_index").asInt(0),
                    truncate(content, MAX_SNIPPET_CHARS),
                    row.path("similarity").isNumber() ? row.path("similarity").asDouble() : null,
                    asStrings(m.get("modules")),
                    moves));
        }
        return out;
    }

    // ==================== 工具方法 ====================

    private static final ObjectMapper STATIC_MAPPER = new ObjectMapper();

    private static ObjectMapper mapperStatic() {
        return STATIC_MAPPER;
    }

    private static String stableKey(PaperPageRecord p) {
        return p.doi().trim().toLowerCase(Locale.ROOT) + "|" + p.page() + "|" + p.chunkIndex();
    }

    private static String keyOf(PaperPageRecord p) {
        return p.doi().trim().toLowerCase(Locale.ROOT);
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('$').append(i + 1);
        }
        return sb.toString();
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

    private static void putOrNull(ObjectNode row, String key, Integer value) {
        if (value == null) {
            row.putNull(key);
        } else {
            row.put(key, value);
        }
    }

    private static void putOrNull(ObjectNode row, String key, String value) {
        if (isBlank(value)) {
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
