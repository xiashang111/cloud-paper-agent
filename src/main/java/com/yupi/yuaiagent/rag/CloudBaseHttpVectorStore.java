package com.yupi.yuaiagent.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CloudBase 个人版 PostgreSQL 的 HTTP 版 VectorStore。
 *
 * <p>个人版 PG 跑在共享集群上，不提供 TCP/JDBC 直连地址，因此改用平台 HTTP 通道：
 * <ul>
 *     <li>写入 / 删除：PostgREST {@code /v1/rdb/rest/vector_store}</li>
 *     <li>相似度检索：{@code /v1/rdb/exec-pgsql}（只读事务，参数化 {@code $1::vector}）</li>
 * </ul>
 * 表结构、HNSW 索引与只读角色授权由 CLI 一次性建好，本类只负责运行时读写。
 * 鉴权复用环境变量 CLOUDBASE_API_KEY，不需要额外的数据库连接信息。
 */
public class CloudBaseHttpVectorStore implements VectorStore {

    private static final Logger log = LoggerFactory.getLogger(CloudBaseHttpVectorStore.class);

    /** 百炼 qwen3.7-text-embedding 单次最多 20 行，留余量按 10 行一批。 */
    private static final int EMBEDDING_BATCH_SIZE = 10;

    private static final String SEARCH_SQL = """
            SELECT id::text AS id, content, metadata,
                   1 - (embedding <=> $1::vector) AS similarity
            FROM public.vector_store
            WHERE 1 - (embedding <=> $1::vector) >= $2
            ORDER BY embedding <=> $1::vector
            LIMIT $3
            """;

    private final EmbeddingModel embeddingModel;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final String restUrl;
    private final String sqlUrl;
    private final String apiKey;

    public CloudBaseHttpVectorStore(EmbeddingModel embeddingModel, String rdbBaseUrl, String apiKey) {
        this.embeddingModel = embeddingModel;
        String base = rdbBaseUrl.endsWith("/")
                ? rdbBaseUrl.substring(0, rdbBaseUrl.length() - 1)
                : rdbBaseUrl;
        this.restUrl = base + "/rest/vector_store";
        this.sqlUrl = base + "/exec-pgsql";
        this.apiKey = apiKey;
    }

    @Override
    public String getName() {
        return "CloudBaseHttpVectorStore";
    }

    /** 启动时判断是否已经灌过文档，避免每次启动重复写入。 */
    public long count() {
        String body = sql("SELECT count(*) AS n FROM public.vector_store", List.of());
        try {
            JsonNode rows = mapper.readTree(body);
            return rows.isEmpty() ? 0L : rows.get(0).path("n").asLong();
        } catch (Exception e) {
            throw new IllegalStateException("解析向量库行数失败: " + body, e);
        }
    }

    @Override
    public void add(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        for (int start = 0; start < documents.size(); start += EMBEDDING_BATCH_SIZE) {
            int end = Math.min(start + EMBEDDING_BATCH_SIZE, documents.size());
            List<Document> batch = documents.subList(start, end);
            List<String> texts = batch.stream().map(Document::getText).toList();
            List<float[]> vectors = embeddingModel.embed(texts);
            if (vectors.size() != batch.size()) {
                throw new IllegalStateException("embedding 返回数量与文档数量不一致: "
                        + vectors.size() + " vs " + batch.size());
            }
            ArrayNode rows = mapper.createArrayNode();
            for (int i = 0; i < batch.size(); i++) {
                Document doc = batch.get(i);
                ObjectNode row = mapper.createObjectNode();
                row.put("id", asUuid(doc.getId()));
                row.put("content", doc.getText());
                row.set("metadata", mapper.valueToTree(
                        doc.getMetadata() == null ? Map.of() : doc.getMetadata()));
                row.put("embedding", vectorLiteral(vectors.get(i)));
                rows.add(row);
            }
            send(restUrl, "POST", rows.toString());
        }
        log.info("CloudBase 向量库写入 {} 个文档片段（每批 {} 条）",
                documents.size(), EMBEDDING_BATCH_SIZE);
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        if (request == null || request.getQuery() == null || request.getQuery().isBlank()) {
            return List.of();
        }
        if (request.hasFilterExpression()) {
            log.warn("CloudBaseHttpVectorStore 暂不支持 filterExpression，已忽略该条件");
        }
        // 这里真实调用百炼 qwen3.7-text-embedding 把用户问题向量化，
        // 因此「知识库问答」模式每次对话都会产生一次 embedding 用量。
        float[] queryVector = embeddingModel.embed(request.getQuery());
        log.info("[RAG] 查询已向量化（dim={}），百炼 embedding 调用完成，开始检索 CloudBase 向量库",
                queryVector.length);
        double threshold = request.getSimilarityThreshold();
        int topK = Math.max(1, request.getTopK());
        String body = sql(SEARCH_SQL, List.of(vectorLiteral(queryVector), threshold, topK));
        try {
            JsonNode rows = mapper.readTree(body);
            List<Document> result = new ArrayList<>();
            for (JsonNode row : rows) {
                Map<String, Object> metadata = mapper.convertValue(row.path("metadata"),
                        new TypeReference<Map<String, Object>>() {
                        });
                result.add(Document.builder()
                        .id(row.path("id").asText())
                        .text(row.path("content").asText(""))
                        .metadata(metadata == null ? new HashMap<>() : metadata)
                        .score(row.path("similarity").asDouble())
                        .build());
            }
            log.info("[RAG] CloudBase 向量库命中 {} 条文档（topK={}, threshold={}）",
                    result.size(), topK, threshold);
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("解析向量检索结果失败: " + body, e);
        }
    }

    @Override
    public void delete(List<String> idList) {
        if (idList == null || idList.isEmpty()) {
            return;
        }
        List<String> uuids = idList.stream().map(CloudBaseHttpVectorStore::asUuid).distinct().toList();
        String url = restUrl + "?id=in.(" + String.join(",", uuids) + ")";
        send(url, "DELETE", null);
        log.info("CloudBase 向量库删除 {} 条记录", uuids.size());
    }

    @Override
    public void delete(Filter.Expression filterExpression) {
        throw new UnsupportedOperationException(
                "CloudBaseHttpVectorStore 不支持按过滤表达式删除，请使用 delete(List<String>)");
    }

    private String sql(String statement, List<Object> parameters) {
        ObjectNode body = mapper.createObjectNode();
        body.put("sql", statement);
        body.set("parameters", mapper.valueToTree(parameters));
        return send(sqlUrl, "POST", body.toString());
    }

    private String send(String url, String method, String jsonBody) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json");
            if (jsonBody == null) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            }
            HttpResponse<String> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("CloudBase RDB " + method + " -> HTTP "
                        + response.statusCode() + ": " + response.body());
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

    /** PostgREST 的列是 uuid，非 UUID 的文档 id 稳定映射成 UUID。 */
    private static String asUuid(String id) {
        if (id == null || id.isBlank()) {
            return UUID.randomUUID().toString();
        }
        try {
            return UUID.fromString(id).toString();
        } catch (IllegalArgumentException e) {
            return UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
        }
    }
}
