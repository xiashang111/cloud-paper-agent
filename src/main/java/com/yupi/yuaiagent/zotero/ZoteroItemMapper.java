package com.yupi.yuaiagent.zotero;

import com.fasterxml.jackson.databind.JsonNode;
import com.yupi.yuaiagent.paper.PaperRecord;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Zotero Web API v3 条目 → 云端 {@link PaperRecord} 的纯函数映射。
 *
 * <p>抽成静态类是为了不依赖 Spring / HTTP，可直接用固定 JSON 做单元测试；
 * 同时与离线脚本 {@code scripts/export_zotero.py} 保持同一套稳定键规则：
 * 有 DOI 用 DOI，无 DOI 用 {@code zotero:<itemKey>}，保证增量 upsert 不会
 * 因为「同一篇文献两种键」而产生重复记录。
 */
public final class ZoteroItemMapper {

    private static final Pattern ZOTERO_KEY = Pattern.compile("^[A-Z0-9]{8}$");
    private static final Set<String> SKIP_TYPES = Set.of("attachment", "note", "annotation");
    private static final Set<String> DOI_PREFIXES = Set.of(
            "https://doi.org/", "http://doi.org/", "https://dx.doi.org/",
            "http://dx.doi.org/", "doi:", "https://www.doi.org/");

    private ZoteroItemMapper() {
    }

    public static List<PaperRecord> mapItems(JsonNode items) {
        List<PaperRecord> out = new ArrayList<>();
        if (items == null || !items.isArray()) {
            return out;
        }
        for (JsonNode item : items) {
            PaperRecord record = mapItem(item);
            if (record != null) {
                out.add(record);
            }
        }
        return out;
    }

    public static PaperRecord mapItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            return null;
        }
        JsonNode data = item.path("data");
        if (!data.isObject()) {
            return null;
        }
        String type = text(data, "itemType");
        if (SKIP_TYPES.contains(type.toLowerCase(Locale.ROOT))) {
            return null;
        }
        String title = text(data, "title");
        if (title.isBlank()) {
            return null;
        }

        PaperRecord record = new PaperRecord();
        record.setTitle(title);
        String key = text(item, "key");
        record.setZoteroKey(key.isBlank() ? null : key);
        record.setItemType(type.isBlank() ? null : type);
        record.setSource("zotero-api");

        String doi = cleanDoi(text(data, "DOI"));
        // 与 PaperLibraryService.stableKey 完全一致：无 DOI 时落 zotero:<key>。
        record.setDoi(doi.isBlank() ? ("zotero:" + (key.isBlank() ? title : key)) : doi);
        record.setAuthors(creators(data.get("creators")));
        Integer year = yearOf(text(data, "date"));
        record.setYear(year);
        record.setVenue(nullIfBlank(firstNonBlank(data,
                "publicationTitle", "proceedingsTitle", "bookTitle", "repository", "publisher")));
        record.setAbstractText(nullIfBlank(text(data, "abstractNote")));
        record.setUrl(nullIfBlank(text(data, "url")));
        record.setCitationKey(nullIfBlank(text(data, "citationKey")));
        record.setTopics(tags(data.get("tags")));
        // modules 留空，交给 PaperLibraryService 按分类/标签/标题/摘要统一推断，
        // 避免两处规则漂移。
        return record;
    }

    /**
     * 从 /deleted 响应里提取被删条目的 key。
     * v3 不同版本返回结构略有差异（顶层 items 数组或 deleted.items），
     * 因此这里做受控的递归扫描：只收 8 位 Zotero key 形态的字符串。
     */
    public static List<String> extractDeletedKeys(JsonNode node) {
        Set<String> keys = new LinkedHashSet<>();
        collectKeys(node, keys, 0);
        return new ArrayList<>(keys);
    }

    private static void collectKeys(JsonNode node, Set<String> out, int depth) {
        if (node == null || depth > 6) {
            return;
        }
        if (node.isTextual()) {
            String value = node.asText("").trim();
            if (ZOTERO_KEY.matcher(value).matches()) {
                out.add(value);
            }
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                collectKeys(child, out, depth + 1);
            }
            return;
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                // settings / version 这类数值字段不参与扫描
                collectKeys(entry.getValue(), out, depth + 1);
            }
        }
    }

    public static String cleanDoi(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isBlank()) {
            return "";
        }
        String lower = value.toLowerCase(Locale.ROOT);
        for (String prefix : DOI_PREFIXES) {
            if (lower.startsWith(prefix)) {
                value = value.substring(prefix.length()).trim();
                break;
            }
        }
        // 去掉 DOI 末尾常见的标点与 Markdown 反引号
        return value.replaceAll("[`\\s,;.)]+$", "").trim();
    }

    public static Integer yearOf(String date) {
        if (date == null) {
            return null;
        }
        for (String token : date.replace("-", " ").replace("/", " ").split("\\s+")) {
            if (token.length() == 4 && token.chars().allMatch(Character::isDigit)) {
                int year = Integer.parseInt(token);
                if (year >= 1500 && year <= 2100) {
                    return year;
                }
            }
        }
        return null;
    }

    private static List<String> creators(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode creator : node) {
            String first = text(creator, "firstName");
            String last = text(creator, "lastName");
            String name = (first + " " + last).trim();
            if (!name.isBlank()) {
                out.add(name);
            }
        }
        return out;
    }

    private static List<String> tags(JsonNode node) {
        Set<String> out = new LinkedHashSet<>();
        if (node == null || !node.isArray()) {
            return List.of();
        }
        for (JsonNode tag : node) {
            String value = tag.isTextual() ? tag.asText("") : text(tag, "tag");
            if (!value.isBlank()) {
                out.add(value.trim());
            }
        }
        return new ArrayList<>(out);
    }

    private static String firstNonBlank(JsonNode data, String... fields) {
        for (String field : fields) {
            String value = text(data, field);
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return "";
        }
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    private static String nullIfBlank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
