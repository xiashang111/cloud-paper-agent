package com.yupi.yuaiagent.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * CloudBase 个人版 PostgreSQL 的通用 HTTP 通道客户端。
 *
 * <p>个人版跑在共享集群上，不提供 TCP/JDBC 直连，因此统一走两个端点：
 * <ul>
 *     <li>PostgREST {@code /v1/rdb/rest/<table>}：插入 / 删除 / 简单查询</li>
 *     <li>{@code /v1/rdb/exec-pgsql}：参数化只读 SQL（向量检索、聚合查询）</li>
 * </ul>
 *
 * <p>与 {@link CloudBaseHttpVectorStore} 使用同一套鉴权和参数化约定，
 * 但独立成类，避免改动已经验证过的向量库实现。
 */
public class CloudBaseRdbClient {

    private static final Logger log = LoggerFactory.getLogger(CloudBaseRdbClient.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final String restBase;
    private final String sqlUrl;
    private final String apiKey;

    public CloudBaseRdbClient(String rdbBaseUrl, String apiKey) {
        String base = rdbBaseUrl.endsWith("/")
                ? rdbBaseUrl.substring(0, rdbBaseUrl.length() - 1)
                : rdbBaseUrl;
        this.restBase = base + "/rest";
        this.sqlUrl = base + "/exec-pgsql";
        this.apiKey = apiKey;
    }

    /** 执行参数化只读 SQL，返回解析后的 JSON（通常是行数组）。 */
    public JsonNode sql(String statement, List<Object> parameters) {
        ObjectNode body = mapper.createObjectNode();
        body.put("sql", statement);
        body.set("parameters", mapper.valueToTree(parameters));
        String raw = send(sqlUrl, "POST", body.toString(), null);
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException("解析 SQL 网关响应失败: " + raw, e);
        }
    }

    /** PostgREST 请求。query 传形如 {@code select=doi} 的原始查询串，可为 null。 */
    public String rest(String table, String method, String query, String jsonBody) {
        return rest(table, method, query, jsonBody, null);
    }

    /**
     * 带自定义请求头的 PostgREST 请求。
     *
     * <p>主要用于 {@code Prefer: resolution=merge-duplicates, return=minimal} 的批量 upsert：
     * 写法层回填与 Zotero 增量同步都要「只更新提供的列」，不能把 content / embedding
     * 重新写一遍（既贵又会破坏已标定的向量）。
     */
    public String rest(String table, String method, String query, String jsonBody,
                       Map<String, String> headers) {
        String url = restBase + "/" + table + (query == null || query.isBlank() ? "" : "?" + query);
        return send(url, method, jsonBody, headers);
    }

    /** 构造 PostgREST 的 eq 过滤值，做 URL 编码并防止特殊字符破坏查询串。 */
    public static String eq(String column, String value) {
        return column + "=eq." + URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    private String send(String url, String method, String jsonBody, Map<String, String> extraHeaders) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json");
            if (extraHeaders != null) {
                extraHeaders.forEach(builder::header);
            }
            if (jsonBody == null) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            }
            HttpResponse<String> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                log.warn("[cloudbase-rdb] {} {} -> HTTP {}: {}", method, url, status, response.body());
                throw new IllegalStateException("CloudBase RDB " + method + " -> HTTP "
                        + status + ": " + response.body());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("CloudBase RDB 请求被中断", e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("CloudBase RDB 请求失败: " + e.getMessage(), e);
        }
    }
}
