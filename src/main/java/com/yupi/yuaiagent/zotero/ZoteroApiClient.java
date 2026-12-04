package com.yupi.yuaiagent.zotero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Zotero Web API v3 只读客户端。
 *
 * <p>为什么直连 HTTP 而不用 Zotero MCP：
 * <ul>
 *     <li>stdio 型 MCP 依赖本地 Zotero 客户端，与「完全云端跑」冲突；</li>
 *     <li>SSE 型 MCP 要多部署一个常驻服务，CloudRun 缩容到 0 时多一个故障点；</li>
 *     <li>增量能力本来就来自 Web API 的 {@code since=<libraryVersion>} 与响应头
 *         {@code Last-Modified-Version}，MCP 只是包一层；</li>
 *     <li>同步是确定性后台任务（拉增量 → 幂等 upsert → 推进检查点），
 *         不该交给「模型决定要不要调工具」。</li>
 * </ul>
 *
 * <p>可靠性契约：连接/请求都有上界，429 不做重试放大（只把错误返回给调用方，
 * 本次不推进检查点，下轮自然重放），任何异常都不会让定时任务打挂容器。
 */
public class ZoteroApiClient {

    private static final Logger log = LoggerFactory.getLogger(ZoteroApiClient.class);

    private final String baseUrl;
    private final String userId;
    private final String apiKey;
    private final int timeoutSeconds;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public ZoteroApiClient(String baseUrl, String userId, String apiKey, int timeoutSeconds) {
        this.baseUrl = baseUrl == null || baseUrl.isBlank()
                ? "https://api.zotero.org" : trimSlash(baseUrl);
        this.userId = userId == null ? "" : userId.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.timeoutSeconds = Math.max(2, Math.min(timeoutSeconds, 30));
    }

    public boolean configured() {
        return !userId.isEmpty() && !apiKey.isEmpty();
    }

    /** 一页变更条目 + 整库当前版本号。 */
    public record Page(JsonNode items, long libraryVersion, int totalResults) {
    }

    /**
     * 拉取自 {@code since} 以来变更的顶层文献条目。
     * 用 {@code itemType=-attachment} 在服务端排除附件，笔记/标注在映射层再过滤。
     */
    public Page fetchItems(long since, int start, int limit) {
        String query = "since=" + Math.max(0, since)
                + "&format=json&itemType=-attachment"
                + "&limit=" + Math.max(1, Math.min(limit, 100))
                + "&start=" + Math.max(0, start);
        Response response = get("/users/" + enc(userId) + "/items?" + query);
        JsonNode body = response.json();
        JsonNode items = body != null && body.isArray()
                ? body : (body == null ? mapper.createArrayNode() : body.path("items"));
        return new Page(items, response.parsedLibraryVersion(since), response.parsedTotalResults());
    }

    /**
     * 拉取自 {@code since} 以来被删除的条目 key。
     *
     * <p>本阶段只上报、不物理删除：云端 papers / 摘要向量 / 3413 个页块是三份关联数据，
     * 误删的恢复成本远高于「多留一篇」。调用方在同步结果里给出 deletedKeys，
     * 由用户决定后续清理策略。
     */
    public JsonNode fetchDeleted(long since) {
        Response response = get("/users/" + enc(userId) + "/deleted?since=" + Math.max(0, since));
        return response.json() == null ? mapper.createObjectNode() : response.json();
    }

    private record Response(JsonNode json, String lastModifiedVersion, String totalResults) {
        public long parsedLibraryVersion(long fallback) {
            try {
                return lastModifiedVersion == null ? fallback
                        : Long.parseLong(lastModifiedVersion.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        public int parsedTotalResults() {
            try {
                return totalResults == null ? 0 : Integer.parseInt(totalResults.trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    private Response get(String path) {
        if (!configured()) {
            throw new IllegalStateException("未配置 ZOTERO_USER_ID / ZOTERO_API_KEY");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Zotero-API-Version", "3")
                    .header("Zotero-API-Key", apiKey)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 429) {
                // 不重试：限流放大只会让下一轮更差。抛错后本轮不推进检查点，下轮重放。
                throw new IllegalStateException("Zotero API 限流 (429)，本轮不同步，下轮自动重放");
            }
            if (status < 200 || status >= 300) {
                throw new IllegalStateException("Zotero API HTTP " + status + ": "
                        + abbreviate(response.body()));
            }
            JsonNode json;
            try {
                json = mapper.readTree(response.body());
            } catch (Exception e) {
                throw new IllegalStateException("Zotero API 返回非 JSON: "
                        + abbreviate(response.body()), e);
            }
            return new Response(json,
                    response.headers().firstValue("Last-Modified-Version").orElse(null),
                    response.headers().firstValue("Total-Results").orElse(null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Zotero API 请求被中断", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Zotero API 请求失败: " + e.getMessage(), e);
        }
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
