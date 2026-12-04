package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 引用溯源校验：把模型声称引用的 DOI 拿去云端 papers 表反查，只认可库内真实记录。
 *
 * <p>这是「不编造引用」的最后一道防线，刻意放在服务端而不是靠提示词约束：
 * 模型可以输出任意 DOI，但只有能通过校验的才会进入引用列表、BibTeX 与 Markdown。
 * 元数据（作者/年份/期刊）一律来自数据库，BibTeX 由 Java 确定性拼装，
 * 不让模型代写，避免字段级幻觉。
 *
 * <p>通道约束沿用项目约定：复杂查询走 exec-pgsql 参数化只读 SQL，
 * 且只拼标量占位符，不把 DOI 直接拼进 SQL 文本。
 */
public class CitationVerifier {

    private static final Logger log = LoggerFactory.getLogger(CitationVerifier.class);

    private static final Pattern DOI_PATTERN = Pattern.compile(
            "(?:https?://(?:dx\\.)?doi\\.org/)?(10\\.\\d{4,9}/[^\\s,;)\\]}>\"`*'，。；、）】]+)",
            Pattern.CASE_INSENSITIVE);
    private static final int MAX_DOIS = 30;
    private static final String SELECT_SQL_PREFIX =
            "SELECT doi, title, authors, year, venue, url, citation_key, item_type "
                    + "FROM public.papers WHERE lower(doi) IN (";

    /** 统计每个 DOI 已建立页级全文索引的页数，供 SSE 核验块展示「可定位到页码」。 */
    private static final String PAGE_COVERAGE_SQL_PREFIX = """
            SELECT lower(metadata->>'doi') AS doi,
                   count(DISTINCT (metadata->>'page')::int) AS pages
            FROM public.vector_store
            WHERE metadata->>'kind' = 'paper_page'
              AND lower(metadata->>'doi') IN (
            """;

    private final CloudBaseRdbClient rdb;
    private final ObjectMapper mapper = new ObjectMapper();

    public CitationVerifier(CloudBaseRdbClient rdb) {
        this.rdb = rdb;
    }

    /** 本地 / 非 cloudbase profile 下的空实现：不做校验，也不抛异常。 */
    public static CitationVerifier noop() {
        return new CitationVerifier(null);
    }

    /**
     * @param pages 该文献在本轮页级证据中命中到的 PDF 物理页码，升序去重；
     *              由服务端从检索结果注入，不由模型编写。空列表表示尚无页级证据。
     */
    public record Citation(String doi, String title, List<String> authors, Integer year,
                           String venue, String url, String citationKey, String itemType,
                           List<Integer> pages) {
    }

    /** available=false 表示数据库不可用，此时「未核实」不等于「文献不存在」。 */
    public record Verification(List<Citation> citations, List<String> rejected, boolean available) {
    }

    /** 从任意文本里抽取 DOI，去掉 doi.org 前缀和句尾标点，保持出现顺序去重。 */
    public static List<String> extractDois(String text) {
        Set<String> result = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Matcher matcher = DOI_PATTERN.matcher(text);
        while (matcher.find() && result.size() < MAX_DOIS) {
            String doi = normalize(matcher.group(1));
            if (!doi.isBlank()) {
                result.add(doi);
            }
        }
        return new ArrayList<>(result);
    }

    /** 批量反查；返回的 citations 顺序与输入一致，便于生成稳定的 [1][2] 编号。 */
    public Verification verify(Collection<String> rawDois) {
        return verify(rawDois, java.util.Map.of());
    }

    /**
     * 带页级证据的反查：页码来自本轮 PDF 页块检索结果，确定性注入引用，
     * 模型无需（也不允许）自己编写页码。
     *
     * @param pageHints key 为小写 DOI，value 为该 DOI 命中的 PDF 物理页码集合
     */
    public Verification verify(Collection<String> rawDois,
                               java.util.Map<String, Set<Integer>> pageHints) {
        java.util.Map<String, Set<Integer>> hints = pageHints == null
                ? java.util.Map.of() : pageHints;
        List<String> dois = new ArrayList<>();
        if (rawDois != null) {
            for (String raw : rawDois) {
                String doi = normalize(raw);
                if (!doi.isBlank() && !dois.contains(doi)) {
                    dois.add(doi);
                }
            }
        }
        if (dois.size() > MAX_DOIS) {
            dois = new ArrayList<>(dois.subList(0, MAX_DOIS));
        }
        if (dois.isEmpty()) {
            return new Verification(List.of(), List.of(), rdb != null);
        }
        if (rdb == null) {
            return new Verification(List.of(), dois, false);
        }

        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < dois.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('$').append(i + 1);
            }
            List<Object> params = new ArrayList<>();
            for (String doi : dois) {
                params.add(doi.toLowerCase(Locale.ROOT));
            }
            JsonNode rows = rdb.sql(SELECT_SQL_PREFIX + sb + ")", params);

            java.util.Map<String, Citation> byDoi = new java.util.LinkedHashMap<>();
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    String doi = row.path("doi").asText("");
                    if (doi.isBlank()) {
                        continue;
                    }
                    byDoi.put(normalize(doi).toLowerCase(Locale.ROOT), toCitation(row));
                }
            }
            List<Citation> verified = new ArrayList<>();
            List<String> rejected = new ArrayList<>();
            for (String doi : dois) {
                Citation citation = byDoi.get(doi.toLowerCase(Locale.ROOT));
                if (citation == null) {
                    rejected.add(doi);
                } else {
                    verified.add(withPages(citation, hints));
                }
            }
            log.info("[citation] 校验完成 verified={} rejected={}", verified.size(), rejected.size());
            return new Verification(verified, rejected, true);
        } catch (Exception e) {
            log.warn("[citation] 反查失败，按不可用降级: {}", e.toString());
            return new Verification(List.of(), dois, false);
        }
    }

    /** SSE 回答末尾追加的核验块内容（JSON 字符串，前端解析后渲染，不进正文）。 */
    public String auditJson(String answerText) {
        return auditJson(answerText, java.util.Map.of());
    }

    public String auditJson(String answerText, java.util.Map<String, Set<Integer>> pageHints) {
        Verification verification = verify(extractDois(answerText), pageHints);
        java.util.Map<String, Integer> coverage = pageCoverage(verification.citations());
        ObjectNode root = mapper.createObjectNode();
        root.put("available", verification.available());
        root.put("verifiedCount", verification.citations().size());
        root.put("rejectedCount", verification.rejected().size());
        ArrayNode arr = root.putArray("citations");
        for (Citation citation : verification.citations()) {
            ObjectNode node = arr.addObject();
            node.put("doi", citation.doi());
            node.put("title", citation.title());
            if (citation.year() != null) {
                node.put("year", citation.year());
            }
            ArrayNode pages = node.putArray("pages");
            citation.pages().forEach(pages::add);
            node.put("pageCount", coverage.getOrDefault(
                    citation.doi().toLowerCase(Locale.ROOT), 0));
        }
        ArrayNode rejected = root.putArray("rejected");
        verification.rejected().forEach(rejected::add);
        return root.toString();
    }

    /** 确定性生成 BibTeX：所有字段来自数据库，不经过模型。 */
    public String bibtex(List<Citation> citations) {
        if (citations == null || citations.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < citations.size(); i++) {
            Citation c = citations.get(i);
            if (i > 0) {
                sb.append('\n');
            }
            sb.append('@').append(bibType(c.itemType())).append('{').append(bibKey(c, i + 1)).append(",\n");
            sb.append("  title   = {").append(escape(c.title())).append("},\n");
            if (!c.authors().isEmpty()) {
                sb.append("  author  = {").append(escape(String.join(" and ", c.authors()))).append("},\n");
            }
            if (c.year() != null) {
                sb.append("  year    = {").append(c.year()).append("},\n");
            }
            if (c.venue() != null && !c.venue().isBlank()) {
                sb.append("  journal = {").append(escape(c.venue())).append("},\n");
            }
            sb.append("  doi     = {").append(escape(c.doi())).append("}");
            if (!c.pages().isEmpty()) {
                sb.append(",\n  pages   = {").append(formatPages(c.pages(), ", ")).append('}');
            }
            if (c.url() != null && !c.url().isBlank()) {
                sb.append(",\n  url     = {").append(escape(c.url())).append('}');
            }
            sb.append("\n}\n");
        }
        return sb.toString();
    }

    /** 确定性生成 Markdown 参考文献列表。 */
    public String markdown(List<Citation> citations) {
        if (citations == null || citations.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < citations.size(); i++) {
            Citation c = citations.get(i);
            sb.append('[').append(i + 1).append("] ");
            if (!c.authors().isEmpty()) {
                sb.append(String.join(", ", c.authors())).append(". ");
            }
            sb.append(c.title() == null ? "" : c.title()).append(". ");
            if (c.venue() != null && !c.venue().isBlank()) {
                sb.append(c.venue()).append(", ");
            }
            if (c.year() != null) {
                sb.append(c.year()).append(". ");
            }
            sb.append("https://doi.org/").append(c.doi() == null ? "" : c.doi());
            if (!c.pages().isEmpty()) {
                sb.append(" (PDF p. ").append(formatPages(c.pages(), ", ")).append(')');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 页码格式化：{@code [1,2,4]} → {@code "1, 2, 4"}，页码本身来自数据库检索结果。 */
    private static String formatPages(List<Integer> pages, String separator) {
        if (pages == null || pages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pages.size(); i++) {
            if (i > 0) {
                sb.append(separator);
            }
            sb.append(pages.get(i));
        }
        return sb.toString();
    }

    private Citation toCitation(JsonNode row) {
        List<String> authors = new ArrayList<>();
        JsonNode authorsNode = row.get("authors");
        if (authorsNode != null && authorsNode.isArray()) {
            for (JsonNode a : authorsNode) {
                authors.add(a.asText(""));
            }
        }
        return new Citation(
                row.path("doi").asText(""),
                row.path("title").asText(""),
                authors,
                row.path("year").isNumber() ? row.path("year").asInt() : null,
                blankToNull(row.path("venue").asText("")),
                blankToNull(row.path("url").asText("")),
                blankToNull(row.path("citation_key").asText("")),
                blankToNull(row.path("item_type").asText("")),
                List.of()
        );
    }

    /** 把页级证据命中到的物理页码注入引用；页码升序去重、最多 8 个，防止输出膨胀。 */
    private static Citation withPages(Citation c, java.util.Map<String, Set<Integer>> hints) {
        Set<Integer> raw = hints.get(c.doi() == null ? ""
                : c.doi().toLowerCase(Locale.ROOT));
        if (raw == null || raw.isEmpty()) {
            return c;
        }
        List<Integer> pages = raw.stream()
                .filter(p -> p != null && p > 0)
                .sorted()
                .limit(8)
                .toList();
        return new Citation(c.doi(), c.title(), c.authors(), c.year(), c.venue(),
                c.url(), c.citationKey(), c.itemType(), pages);
    }

    /** 查询这些 DOI 已建立页级索引的页数；失败时返回空 Map，不影响核验块主流程。 */
    private java.util.Map<String, Integer> pageCoverage(List<Citation> citations) {
        java.util.Map<String, Integer> out = new java.util.HashMap<>();
        if (rdb == null || citations == null || citations.isEmpty()) {
            return out;
        }
        List<String> dois = citations.stream()
                .map(c -> c.doi() == null ? "" : c.doi().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isBlank())
                .distinct()
                .limit(MAX_DOIS)
                .toList();
        if (dois.isEmpty()) {
            return out;
        }
        try {
            StringBuilder sb = new StringBuilder(PAGE_COVERAGE_SQL_PREFIX);
            for (int i = 0; i < dois.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append('$').append(i + 1);
            }
            sb.append(") GROUP BY 1");
            JsonNode rows = rdb.sql(sb.toString(), new ArrayList<Object>(dois));
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    out.put(row.path("doi").asText("").toLowerCase(Locale.ROOT),
                            row.path("pages").asInt(0));
                }
            }
        } catch (Exception e) {
            log.warn("[citation] 页级索引覆盖查询失败（不影响核验）: {}", e.toString());
        }
        return out;
    }

    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String doi = raw.trim();
        int idx = doi.indexOf("10.");
        if (idx > 0) {
            doi = doi.substring(idx);
        }
        // 去掉句尾标点（DOI 末尾不可能以这些字符结尾）
        while (!doi.isEmpty() && ".,;:)]}>'\"`*。；，）】".indexOf(doi.charAt(doi.length() - 1)) >= 0) {
            doi = doi.substring(0, doi.length() - 1);
        }
        return doi;
    }

    private static String bibType(String itemType) {
        if (itemType == null) {
            return "misc";
        }
        String t = itemType.toLowerCase(Locale.ROOT);
        if (t.contains("conference")) {
            return "inproceedings";
        }
        if (t.contains("book")) {
            return "book";
        }
        if (t.contains("article") || t.contains("journal")) {
            return "article";
        }
        return "misc";
    }

    /** key 优先用 Zotero citationKey，否则用纯 ASCII 的作者姓+年份，再退化为 refN。 */
    private static String bibKey(Citation c, int index) {
        String candidate = c.citationKey();
        if (candidate == null && !c.authors().isEmpty()) {
            String first = c.authors().get(0).trim();
            int space = first.lastIndexOf(' ');
            String surname = space >= 0 ? first.substring(space + 1) : first;
            candidate = surname + (c.year() == null ? "" : c.year());
        }
        if (candidate != null) {
            String cleaned = candidate.replaceAll("[^A-Za-z0-9]", "");
            if (cleaned.length() >= 3) {
                return cleaned;
            }
        }
        return "ref" + index;
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\textbackslash{}")
                .replace("{", "\\{")
                .replace("}", "\\}")
                .replace("&", "\\&")
                .replace("%", "\\%")
                .replace("$", "\\$")
                .replace("#", "\\#")
                .replace("_", "\\_")
                .replace("~", "\\textasciitilde{}")
                .replace("^", "\\textasciicircum{}");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
