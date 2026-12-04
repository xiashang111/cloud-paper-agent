package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 云端文献库服务的可靠性契约测试。
 *
 * <p>用 JDK 内置 HttpServer 模拟 CloudBase 的 PostgREST 与 exec-pgsql 端点，
 * 不连真实云端、不调百炼 embedding、不依赖 API Key，因此可离线稳定运行。
 */
class PaperLibraryServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final List<Captured> requests = new CopyOnWriteArrayList<>();
    private final Map<String, String> sqlResponses = new ConcurrentHashMap<>();

    private record Captured(String path, String method, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rdb";
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws java.io.IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        requests.add(new Captured(path, exchange.getRequestMethod(), body));
        String response = "[]";
        if (path.endsWith("/exec-pgsql")) {
            String sql = "";
            try {
                sql = MAPPER.readTree(body).path("sql").asText("");
            } catch (Exception ignored) {
            }
            response = sql.contains("FROM public.papers")
                    ? sqlResponses.getOrDefault("existing", "[]")
                    : sqlResponses.getOrDefault("search", "[]");
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private EmbeddingModel fixedEmbedding() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        float[] vector = new float[1536];
        vector[0] = 0.1f;
        when(model.embed(anyString())).thenReturn(vector);
        when(model.embed(anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(vector);
            }
            return vectors;
        });
        return model;
    }

    private PaperLibraryService service() {
        return new PaperLibraryService(new CloudBaseRdbClient(baseUrl, "test-key"), fixedEmbedding());
    }

    private static PaperRecord paper(String doi, String title, String abstractText) {
        PaperRecord p = new PaperRecord();
        p.setDoi(doi);
        p.setTitle(title);
        p.setAbstractText(abstractText);
        return p;
    }

    // ===== 导入 =====

    @Test
    void 导入会写主档与向量且按DOI幂等跳过() throws Exception {
        sqlResponses.put("existing", "[{\"doi\":\"10.1000/exists\"}]");

        PaperLibraryService.ImportResult result = service().importPapers(List.of(
                paper("10.1000/exists", "已有文献", "摘要"),
                paper("10.1000/new", "新文献 survey of methods", "A survey of methods")
        ), "zotero");

        assertEquals(2, result.total());
        assertEquals(1, result.inserted());
        assertEquals(1, result.skipped());
        assertTrue(result.errors().isEmpty());

        long paperWrites = requests.stream().filter(r -> r.path().endsWith("/rest/papers")).count();
        long vectorWrites = requests.stream().filter(r -> r.path().endsWith("/rest/vector_store")).count();
        assertEquals(1, paperWrites);
        assertEquals(1, vectorWrites);

        String payload = requests.stream()
                .filter(r -> r.path().endsWith("/rest/papers"))
                .findFirst().orElseThrow().body();
        JsonNode rows = MAPPER.readTree(payload);
        assertEquals(1, rows.size());
        assertEquals("10.1000/new", rows.get(0).path("doi").asText());
        assertTrue(rows.get(0).path("modules").isArray());
        assertTrue(rows.get(0).path("modules").toString().contains("related_work"),
                "模块标签应自动推断并写入");
    }

    @Test
    void 同一批次内重复DOI只写一次() {
        PaperLibraryService.ImportResult result = service().importPapers(List.of(
                paper("10.1/a", "A", "摘要"), paper("10.1/a", "A 重复", "摘要")
        ), "zotero");
        assertEquals(1, result.inserted());
        assertEquals(1, result.skipped());
    }

    @Test
    void 无标题记录被跳过() {
        PaperLibraryService.ImportResult result = service().importPapers(
                List.of(paper("10.1/x", "  ", "摘要")), "zotero");
        assertEquals(0, result.inserted());
        assertEquals(1, result.skipped());
        assertTrue(requests.stream().noneMatch(r -> r.path().endsWith("/rest/papers")));
    }

    @Test
    void 向量写入失败不吞掉主档且记录可重放错误() {
        // 让 vector_store 写入返回 500
        server.removeContext("/");
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            requests.add(new Captured(path, exchange.getRequestMethod(), body));
            String response = "[]";
            if (path.endsWith("/exec-pgsql")) {
                response = "[]";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(path.endsWith("/rest/vector_store") ? 500 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        PaperLibraryService.ImportResult result = service().importPapers(
                List.of(paper("10.1/z", "Z", "摘要")), "zotero");

        assertEquals(1, result.inserted());
        assertFalse(result.errors().isEmpty());
        assertTrue(result.errors().get(0).contains("可重放"));
        assertTrue(requests.stream().anyMatch(r -> r.path().endsWith("/rest/papers")),
                "主档仍应写入，便于重放修复");
        assertTrue(requests.stream().anyMatch(r -> r.path().endsWith("/rest/import_log")));
    }

    // ===== 检索 =====

    @Test
    void 检索命中过少时自动回退全库补充() throws Exception {
        sqlResponses.put("search", "[{\"id\":\"1\",\"content\":\"摘要内容\",\"metadata\":"
                + "{\"kind\":\"paper\",\"doi\":\"10.1/one\",\"title\":\"One\",\"year\":2023,"
                + "\"modules\":[\"method\"],\"topics\":[]},\"similarity\":0.6}]");

        List<PaperLibraryService.PaperCard> cards = service().search("method", "LLM 评估", 5);

        assertFalse(cards.isEmpty());
        long sqlCalls = requests.stream().filter(r -> r.path().endsWith("/exec-pgsql")).count();
        assertTrue(sqlCalls >= 2, "模块命中 <2 条时应再发一次全库检索补召回");
    }

    @Test
    void 检索服务异常时返回空列表而非抛异常() {
        server.removeContext("/");
        server.createContext("/", exchange -> {
            byte[] bytes = "not json".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        assertDoesNotThrow(() -> service().search("general", "anything", 3));
        assertEquals(List.of(), service().search("general", "anything", 3));
    }

    @Test
    void 输出JSON包含未编造约束所需的完整字段() throws Exception {
        sqlResponses.put("search", "[{\"id\":\"1\",\"content\":\"标题: A\\n摘要: xxx\","
                + "\"metadata\":{\"kind\":\"paper\",\"doi\":\"10.1/a\",\"title\":\"A\","
                + "\"year\":2022,\"modules\":[\"general\"],\"topics\":[]},\"similarity\":0.55}]");
        String json = PaperLibraryService.toJson(
                service().search("general", "A", 5), "测试说明");
        JsonNode root = MAPPER.readTree(json);
        assertEquals(1, root.path("count").asInt());
        assertEquals("10.1/a", root.path("papers").get(0).path("doi").asText());
        assertTrue(root.path("papers").get(0).has("abstractSnippet"));
    }
}
