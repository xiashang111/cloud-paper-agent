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
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 写法层的两条关键工程契约：
 * ① 回填只改 metadata.moves，绝不动 content / embedding；
 * ② move 下推到 SQL，且存量未打标页块由 Java 用同一套规则实时派生后再过滤。
 */
class PaperPageMoveTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String UNTAGGED_ROWS = """
            [{"id":"11111111-1111-1111-1111-111111111111",
              "content":"However, little is known about low-resource languages in this setting. We propose a new approach.",
              "metadata":{"kind":"paper_page","doi":"10.1000/real","title":"Real Paper",
                          "page":3,"chunk_index":0,"modules":["intro"]}}]
            """;

    private static final String SEARCH_ROWS = """
            [{"id":"11111111-1111-1111-1111-111111111111",
              "content":"However, little is known about low-resource languages in this setting. We propose a new approach.",
              "metadata":{"kind":"paper_page","doi":"10.1000/real","title":"Real Paper",
                          "page":3,"chunk_index":0,"modules":["intro"]},
              "similarity":0.61}]
            """;

    private HttpServer server;
    private CloudBaseRdbClient rdb;
    private final List<Captured> requests = new CopyOnWriteArrayList<>();

    private record Captured(String path, String method, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        rdb = new CloudBaseRdbClient(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rdb", "stub-key");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws java.io.IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new Captured(exchange.getRequestURI().toString(),
                exchange.getRequestMethod(), body));
        String response = "[]";
        if (exchange.getRequestURI().getPath().endsWith("/exec-pgsql")) {
            String sql = extractSql(body);
            if (sql.contains("moves_version") && sql.contains("SELECT id::text")) {
                response = UNTAGGED_ROWS;
            } else if (sql.contains("moves_tagged")) {
                response = "[{\"chunks\":1,\"moves_tagged\":1}]";
            } else if (sql.contains("1 - (embedding")) {
                response = SEARCH_ROWS;
            } else if (sql.contains("FROM public.papers")) {
                response = """
                        [{"doi":"10.1000/real","title":"Real Paper","authors":["A. Author"],
                          "year":2024,"venue":"J","modules":["intro"],"topics":["ML"]}]
                        """;
            }
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String extractSql(String body) {
        try {
            return MAPPER.readTree(body).path("sql").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private EmbeddingModel embeddingModel() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f});
        when(model.embed(org.mockito.ArgumentMatchers.anyList()))
                .thenAnswer(invocation -> {
                    List<String> texts = invocation.getArgument(0);
                    List<float[]> vectors = new ArrayList<>();
                    for (int i = 0; i < texts.size(); i++) {
                        vectors.add(new float[]{0.1f, 0.2f, 0.3f});
                    }
                    return vectors;
                });
        return model;
    }

    @Test
    void 回填只写moves标签不重写正文与向量() throws Exception {
        PaperPageService service = new PaperPageService(rdb, embeddingModel());
        PaperPageService.BackfillResult result = service.backfillMoves(10);

        assertEquals(1, result.scanned());
        assertEquals(1, result.updated());
        assertEquals(0, result.remaining());
        assertEquals("upsert-batch", result.strategy());

        String upsertBody = requests.stream()
                .filter(r -> r.path().contains("on_conflict=id") && "POST".equals(r.method()))
                .map(Captured::body).findFirst().orElse("[]");
        JsonNode row = MAPPER.readTree(upsertBody).get(0);
        assertFalse(row.has("content"), "回填绝不能重写正文");
        assertFalse(row.has("embedding"), "回填绝不能重算或覆盖向量");
        assertTrue(row.path("metadata").path("moves").isArray());
        assertTrue(row.path("metadata").path("moves").toString().contains("gap"));
        assertEquals(WritingMove.RULES_VERSION,
                row.path("metadata").path("moves_version").asText(),
                "回填必须写入规则版本，规则迭代时才能只重算过期的页块");
        assertEquals(3, row.path("metadata").path("page").asInt(),
                "原有 metadata 字段必须原样保留");
    }

    @Test
    void move下推到SQL参数且未打标页块实时派生后过滤() throws Exception {
        PaperPageService service = new PaperPageService(rdb, embeddingModel());

        List<PaperPageService.Evidence> gap = service.searchEvidence(
                "general", "gap", "low-resource", 5, "");
        assertEquals(1, gap.size(), "原文含 little is known，应命中 gap");
        assertTrue(gap.get(0).moves().contains("gap"));

        String searchBody = requests.stream()
                .filter(r -> r.path().endsWith("/exec-pgsql")
                        && extractSql(r.body()).contains("1 - (embedding"))
                .map(Captured::body).findFirst().orElse("{}");
        JsonNode params = MAPPER.readTree(searchBody).path("parameters");
        assertEquals("gap", params.get(5).asText(), "$6 必须是下推的 move 码");
        assertFalse(extractSql(searchBody).contains("little is known"),
                "检索文本只能参数化传入，不能拼进 SQL");

        List<PaperPageService.Evidence> limitation = service.searchEvidence(
                "general", "limitation", "low-resource", 5, "");
        assertTrue(limitation.isEmpty(), "未打标页块派生后不匹配 limitation，应被过滤");
    }

    @Test
    void 新导入的页块自动带moves标签且规则与回填一致() throws Exception {
        PaperPageService service = new PaperPageService(rdb, embeddingModel());
        String text = "However, little is known about low-resource languages in this setting.";
        PaperPageService.ImportResult result = service.importPages(
                List.of(new PaperPageRecord("10.1000/real", "Real Paper", 3, 0, text)),
                "zotero-pdf");
        assertEquals(1, result.inserted());

        String vectorBody = requests.stream()
                .filter(r -> r.path().endsWith("/rest/vector_store") && "POST".equals(r.method()))
                .map(Captured::body).findFirst().orElse("[]");
        JsonNode moves = MAPPER.readTree(vectorBody).get(0).path("metadata").path("moves");
        assertTrue(moves.isArray());
        assertTrue(moves.toString().contains("gap"));
        assertEquals(WritingMove.inferList(text).size(), moves.size(),
                "导入路径与回填路径必须用同一套规则，不能出现两份标签口径");
    }
}
