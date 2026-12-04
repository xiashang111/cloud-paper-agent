package com.yupi.yuaiagent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * 论文发现工具：直连公开学术库 HTTP API，为论文写作补充「候选文献」。
 *
 * <p>设计目标是可靠性，而不是功能数量：
 * <ul>
 *     <li><b>不引入新进程</b>：不用 stdio / SSE MCP Server，就跑在云托管这个 JVM 里，
 *         没有额外服务、长连接、冷启动和协议版本问题。</li>
 *     <li><b>失败不扩散</b>：工具方法捕获一切异常并返回可读文本。Spring AI 的
 *         tool callback 一旦抛异常会中断整轮对话，所以这里绝不让异常逃逸。</li>
 *     <li><b>超时有上界</b>：连接超时 + 单次请求超时，且只对瞬时故障重试一次；
 *         遇到 429 立即切换数据源，不重试放大限流。</li>
 *     <li><b>双源降级</b>：OpenAlex → Crossref → 明确的降级说明。</li>
 *     <li><b>结果裁剪</b>：只返回文献卡片（元数据 + 摘要片段），不返回全文，
 *         避免把大量文本塞进 prompt 造成 token 爆炸。</li>
 *     <li><b>不入库</b>：检索结果只是候选，明确标注未写入本地文献库，防止模型
 *         误以为这些文献已经在自己的 Zotero 库里。</li>
 * </ul>
 *
 * <p>两个数据源都免费且无需 API Key；OpenAlex 可选配置 api_key / mailto 进入
 * polite pool 以获得更稳定的配额。全部配置都有默认值，零配置即可启动。
 */
@Component
@Slf4j
public class PaperDiscoveryTool {

    /** 文献卡片：传给模型的唯一数据结构，字段刻意保持精简。 */
    public record PaperCard(
            String source,
            String title,
            List<String> authors,
            Integer year,
            String doi,
            Integer citations,
            String abstractSnippet,
            String landingUrl,
            String oaPdfUrl
    ) {
    }

    private static final int HARD_MAX_LIMIT = 10;
    private static final int MAX_AUTHORS = 6;
    private static final int ABSTRACT_MAX_CHARS = 360;
    private static final int QUERY_MAX_CHARS = 300;

    private static final String OPENALEX_SELECT =
            "id,doi,title,publication_year,cited_by_count,authorships,"
                    + "abstract_inverted_index,open_access,primary_location";
    private static final String CROSSREF_SELECT =
            "DOI,title,author,published,issued,abstract,is-referenced-by-count,URL";

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http;

    private final String openAlexBaseUrl;
    private final String crossrefBaseUrl;
    private final String contact;
    private final String openAlexApiKey;
    private final int timeoutSeconds;
    private final int defaultLimit;

    public PaperDiscoveryTool(
            @Value("${paper.discovery.openalex-base-url:https://api.openalex.org}") String openAlexBaseUrl,
            @Value("${paper.discovery.crossref-base-url:https://api.crossref.org}") String crossrefBaseUrl,
            @Value("${paper.discovery.contact:}") String contact,
            @Value("${paper.discovery.openalex-api-key:}") String openAlexApiKey,
            @Value("${paper.discovery.timeout-seconds:6}") int timeoutSeconds,
            @Value("${paper.discovery.max-results:5}") int defaultLimit
    ) {
        this.openAlexBaseUrl = trimTrailingSlash(openAlexBaseUrl);
        this.crossrefBaseUrl = trimTrailingSlash(crossrefBaseUrl);
        this.contact = contact == null ? "" : contact.trim();
        this.openAlexApiKey = openAlexApiKey == null ? "" : openAlexApiKey.trim();
        this.timeoutSeconds = timeoutSeconds;
        this.defaultLimit = defaultLimit;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(2, Math.min(5, timeoutSeconds))))
                .build();
    }

    /**
     * 从公开学术库检索候选论文。
     *
     * @param query 英文检索词（学术库对英文覆盖最好）
     * @param limit 期望返回条数，允许为空
     * @return JSON 字符串形式的文献卡片列表；任何失败都返回可读的降级说明
     */
    @Tool(description = "从公开学术库检索候选论文，只返回标题/作者/年份/摘要片段/DOI/引用数等文献卡片，"
            + "不返回论文全文，也不会写入我的文献库。写论文需要补充新文献或想了解某主题有哪些研究时调用。")
    public String discoverPapers(
            @ToolParam(description = "检索关键词，建议用英文论文主题术语，例如 'retrieval augmented generation evaluation'")
            String query,
            @ToolParam(description = "返回条数，1-10，默认 5")
            Integer limit
    ) {
        try {
            return doDiscover(query, limit);
        } catch (Exception e) {
            // 兜底：绝不让异常逃逸到 Spring AI 的 tool callback，否则整轮对话会失败
            log.warn("[paper-discovery] 工具执行异常，降级返回: {}", e.toString());
            return degraded("工具内部异常（" + e.getClass().getSimpleName() + "）");
        }
    }

    private String doDiscover(String query, Integer limit) {
        int n = normalizeLimit(limit);
        String q = normalizeQuery(query);
        if (q == null) {
            return "检索关键词为空或过长，请提供更具体的英文主题词（不超过 " + QUERY_MAX_CHARS + " 字符）。";
        }

        List<PaperCard> cards = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        // 主源：OpenAlex（250M+ 文献，免费）
        String oaUrl = openAlexBaseUrl + "/works?search=" + enc(q)
                + "&per-page=" + n + "&select=" + OPENALEX_SELECT
                + (contact.isEmpty() ? "" : "&mailto=" + enc(contact))
                + (openAlexApiKey.isEmpty() ? "" : "&api_key=" + enc(openAlexApiKey));
        FetchResult oa = fetch(oaUrl);
        if (oa.success()) {
            try {
                cards.addAll(parseOpenAlex(oa.json(), n));
            } catch (Exception e) {
                failures.add("OpenAlex 响应解析失败: " + e.getClass().getSimpleName());
                log.warn("[paper-discovery] OpenAlex 解析失败", e);
            }
        } else {
            failures.add("OpenAlex: " + oa.reason());
        }

        // 备源：仅在主源无有效结果时请求，避免正常情况下产生无谓的外部依赖
        if (cards.isEmpty()) {
            String crUrl = crossrefBaseUrl + "/works?query.bibliographic=" + enc(q)
                    + "&rows=" + n + "&select=" + CROSSREF_SELECT
                    + (contact.isEmpty() ? "" : "&mailto=" + enc(contact));
            FetchResult cr = fetch(crUrl);
            if (cr.success()) {
                try {
                    cards.addAll(parseCrossref(cr.json(), n));
                } catch (Exception e) {
                    failures.add("Crossref 响应解析失败: " + e.getClass().getSimpleName());
                    log.warn("[paper-discovery] Crossref 解析失败", e);
                }
            } else {
                failures.add("Crossref: " + cr.reason());
            }
        }

        if (cards.isEmpty()) {
            log.warn("[paper-discovery] 全部数据源不可用，降级: {}", String.join(" | ", failures));
            return degraded(String.join("；", failures));
        }
        return toJson(cards, failures);
    }

    // ===== HTTP：超时、有限重试、失败分类 =====

    private record FetchResult(boolean success, String reason, JsonNode json) {
        static FetchResult ok(JsonNode json) {
            return new FetchResult(true, "", json);
        }

        static FetchResult fail(String reason) {
            return new FetchResult(false, reason, null);
        }
    }

    /**
     * 单次 GET，只对「超时 / 5xx」重试一次；429 立即返回，由上层切换数据源。
     * 重试次数刻意保守：限流场景下重试只会放大故障。
     */
    private FetchResult fetch(String url) {
        Duration requestTimeout = Duration.ofSeconds(timeoutSeconds);
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(requestTimeout)
                        .header("Accept", "application/json")
                        .header("User-Agent", userAgent())
                        .GET()
                        .build();
                HttpResponse<String> response = http.send(request,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status == 429) {
                    return FetchResult.fail("HTTP 429 限流");
                }
                if (status >= 500) {
                    if (attempt == 0) {
                        log.info("[paper-discovery] HTTP {} 瞬时故障，重试一次", status);
                        continue;
                    }
                    return FetchResult.fail("HTTP " + status);
                }
                if (status < 200 || status >= 300) {
                    return FetchResult.fail("HTTP " + status);
                }
                return FetchResult.ok(mapper.readTree(response.body()));
            } catch (HttpTimeoutException e) {
                if (attempt == 0) {
                    log.info("[paper-discovery] 请求超时，重试一次: {}", url);
                    continue;
                }
                return FetchResult.fail("请求超时（" + timeoutSeconds + "s）");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FetchResult.fail("请求被中断");
            } catch (Exception e) {
                return FetchResult.fail("网络/解析异常: " + e.getClass().getSimpleName());
            }
        }
        return FetchResult.fail("请求失败");
    }

    private String userAgent() {
        return contact.isEmpty()
                ? "yu-ai-agent/1.0 (paper discovery tool)"
                : "yu-ai-agent/1.0 (mailto:" + contact + ")";
    }

    // ===== 解析：只提取必要字段 =====

    /** OpenAlex 的摘要是倒排索引 {word: [positions]}，需要按位置还原成文本。 */
    static String restoreAbstract(JsonNode invertedIndex) {
        if (invertedIndex == null || !invertedIndex.isObject() || invertedIndex.isEmpty()) {
            return "";
        }
        TreeMap<Integer, String> byPosition = new TreeMap<>();
        invertedIndex.fields().forEachRemaining(entry -> {
            String word = entry.getKey();
            JsonNode positions = entry.getValue();
            if (positions != null && positions.isArray()) {
                for (JsonNode p : positions) {
                    byPosition.putIfAbsent(p.asInt(), word);
                }
            }
        });
        return String.join(" ", byPosition.values());
    }

    static List<PaperCard> parseOpenAlex(JsonNode root, int limit) {
        List<PaperCard> cards = new ArrayList<>();
        JsonNode results = root == null ? null : root.path("results");
        if (results == null || !results.isArray()) {
            return cards;
        }
        for (JsonNode work : results) {
            if (cards.size() >= limit) {
                break;
            }
            String title = work.path("title").asText("").trim();
            if (title.isEmpty()) {
                continue;
            }
            List<String> authors = new ArrayList<>();
            for (JsonNode authorship : work.path("authorships")) {
                String name = authorship.path("author").path("display_name").asText("").trim();
                if (!name.isEmpty() && authors.size() < MAX_AUTHORS) {
                    authors.add(name);
                }
            }
            cards.add(new PaperCard(
                    "OpenAlex",
                    truncate(title, 300),
                    authors,
                    intOrNull(work.get("publication_year")),
                    blankToNull(work.path("doi").asText("")),
                    intOrNull(work.get("cited_by_count")),
                    truncate(restoreAbstract(work.get("abstract_inverted_index")), ABSTRACT_MAX_CHARS),
                    blankToNull(work.path("primary_location").path("landing_page_url").asText("")),
                    blankToNull(work.path("open_access").path("oa_url").asText(""))
            ));
        }
        return cards;
    }

    static List<PaperCard> parseCrossref(JsonNode root, int limit) {
        List<PaperCard> cards = new ArrayList<>();
        JsonNode items = root == null ? null : root.path("message").path("items");
        if (items == null || !items.isArray()) {
            return cards;
        }
        for (JsonNode item : items) {
            if (cards.size() >= limit) {
                break;
            }
            String title = firstText(item.path("title"));
            if (title.isEmpty()) {
                continue;
            }
            List<String> authors = new ArrayList<>();
            for (JsonNode author : item.path("author")) {
                String name = (author.path("given").asText("") + " " + author.path("family").asText("")).trim();
                if (!name.isEmpty() && authors.size() < MAX_AUTHORS) {
                    authors.add(name);
                }
            }
            cards.add(new PaperCard(
                    "Crossref",
                    truncate(title, 300),
                    authors,
                    firstYear(item),
                    blankToNull(item.path("DOI").asText("")),
                    intOrNull(item.get("is-referenced-by-count")),
                    truncate(stripTags(item.path("abstract").asText("")), ABSTRACT_MAX_CHARS),
                    blankToNull(item.path("URL").asText("")),
                    null
            ));
        }
        return cards;
    }

    private static Integer firstYear(JsonNode item) {
        for (String key : List.of("published", "issued", "published-print", "published-online")) {
            JsonNode dateParts = item.path(key).path("date-parts");
            if (dateParts.isArray() && !dateParts.isEmpty()
                    && dateParts.get(0).isArray() && !dateParts.get(0).isEmpty()) {
                int year = dateParts.get(0).get(0).asInt();
                if (year > 0) {
                    return year;
                }
            }
        }
        return null;
    }

    private static String firstText(JsonNode array) {
        if (array != null && array.isArray() && !array.isEmpty()) {
            return array.get(0).asText("").trim();
        }
        return array == null ? "" : array.asText("").trim();
    }

    private static String stripTags(String text) {
        return text.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
    }

    // ===== 输出：结构化 JSON，明确「未入库」 =====

    private String toJson(List<PaperCard> cards, List<String> failures) {
        ObjectNode root = mapper.createObjectNode();
        root.put("count", cards.size());
        root.put("note", "以下为公开检索到的候选文献卡片，仅含元数据与摘要片段，未写入我的文献库；"
                + "引用前需要用户确认并自行核对原文。");
        ArrayNode papers = root.putArray("papers");
        for (PaperCard card : cards) {
            ObjectNode node = papers.addObject();
            node.put("source", card.source());
            node.put("title", card.title());
            ArrayNode authors = node.putArray("authors");
            for (String author : card.authors()) {
                authors.add(author);
            }
            if (card.year() != null) {
                node.put("year", card.year());
            }
            if (card.doi() != null) {
                node.put("doi", card.doi());
            }
            if (card.citations() != null) {
                node.put("citations", card.citations());
            }
            if (card.abstractSnippet() != null && !card.abstractSnippet().isEmpty()) {
                node.put("abstractSnippet", card.abstractSnippet());
            }
            if (card.landingUrl() != null) {
                node.put("landingUrl", card.landingUrl());
            }
            if (card.oaPdfUrl() != null) {
                node.put("oaPdfUrl", card.oaPdfUrl());
            }
        }
        if (!failures.isEmpty()) {
            ArrayNode warnings = root.putArray("warnings");
            for (String failure : failures) {
                warnings.add(failure);
            }
        }
        return root.toString();
    }

    /** 降级说明必须明确禁止编造文献，否则模型在工具失败时会幻觉出假论文。 */
    private String degraded(String reason) {
        ObjectNode root = mapper.createObjectNode();
        root.put("count", 0);
        root.put("status", "unavailable");
        root.put("reason", reason);
        root.put("instruction", "公开学术库当前不可用，请不要编造任何论文标题、作者或 DOI；"
                + "改为基于用户已有文献或通用知识回答，并提示用户稍后重试或手动提供文献信息。");
        return root.toString();
    }

    // ===== 参数与工具方法 =====

    private int normalizeLimit(Integer limit) {
        int value = (limit == null || limit <= 0) ? defaultLimit : limit;
        return Math.min(value, HARD_MAX_LIMIT);
    }

    private String normalizeQuery(String query) {
        if (query == null) {
            return null;
        }
        String trimmed = query.trim();
        if (trimmed.isEmpty() || trimmed.length() > QUERY_MAX_CHARS) {
            return null;
        }
        return trimmed;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String trimTrailingSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static Integer intOrNull(JsonNode node) {
        return node != null && node.isNumber() ? node.asInt() : null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }
}
