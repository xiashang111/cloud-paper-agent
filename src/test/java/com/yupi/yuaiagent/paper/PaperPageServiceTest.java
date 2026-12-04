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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PDF 页级全文索引的可靠性契约测试。
 *
 * <p>用 JDK 内置 HttpServer 模拟 PostgREST / exec-pgsql，EmbeddingModel 用 Mockito，
 * 完全离线：不连云端、不调百炼、不读本地 PDF。
 */
class PaperPageServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String PAPER_ROWS = """
            [{"doi":"10.1000/real","title":"Real Paper","authors":["A. Author"],
              "year":2024,"venue":"Journal of Tests","modules":["method"],"topics":["ML"]}]
            """;

    private static final String SEARCH_ROWS = """
            [{"id":"11111111-1111-1111-1111-111111111111",
              "content":"We fine-tune the model on page three with LoRA.",
              "metadata":{"kind":"paper_page","doi":"10.1000/real","title":"Real Paper",
                          "page":3,"chunk_index":0,"modules":["method"]},
              "similarity":0.61}]
            """;

    private HttpServer server;
    private CloudBaseRdbClient rdb;
    private EmbeddingModel embeddingModel;
    private final List<Captured> requests = new CopyOnWriteArrayList<>();
    private String existingResponse = "[]";
    private String paperResponse = PAPER_ROWS;
    private String searchResponse = SEARCH_ROWS;
    private String statsResponse = "[{\"chunks\":42,\"papers\":7,\"pages\":31}]";
    private boolean failSql = false;
    private boolean firstSearchEmpty = false;
    private int searchCalls = 0;

    private record Captured(String path, String method, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rdb";
        rdb = new CloudBaseRdbClient(base, "stub-key");

        embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(new float[]{0.1f, 0.2f, 0.3f});
            }
            return vectors;
        });
        when(embeddingModel.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f});
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws java.io.IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new Captured(path, exchange.getRequestMethod(), body));
        String response = "[]";
        int status = 200;
        if (path.endsWith("/exec-pgsql")) {
            if (failSql) {
                status = 500;
                response = "{\"error\":\"stub failure\"}";
            } else {
                String sql = extractSql(body);
                if (sql.contains("FROM public.papers")) {
                    response = paperResponse;
                } else if (sql.contains("count(DISTINCT lower(metadata->>'doi') || '#'")) {
                    response = statsResponse;
                } else if (sql.contains("chunk_index") && sql.contains("SELECT")) {
                    response = existingResponse;
                } else if (sql.contains("1 - (embedding")) {
                    searchCalls++;
                    response = (firstSearchEmpty && searchCalls == 1) ? "[]" : searchResponse;
                }
            }
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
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

    private static PaperPageRecord page(int page, int chunk, String text) {
        return new PaperPageRecord("10.1000/real", "Real Paper", page, chunk, text);
    }

    @Test
    void 导入写入的向量行带kind页码与继承的模块标签() throws Exception {
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        PaperPageService.ImportResult result = service.importPages(
                List.of(page(3, 0, "LoRA fine-tuning details")), "zotero-pdf");

        assertEquals(1, result.inserted());
        String vectorBody = requests.stream()
                .filter(r -> r.path().endsWith("/rest/vector_store"))
                .map(Captured::body).findFirst().orElse("[]");
        JsonNode row = MAPPER.readTree(vectorBody).get(0);
        assertEquals("paper_page", row.path("metadata").path("kind").asText());
        assertEquals(3, row.path("metadata").path("page").asInt());
        assertEquals(0, row.path("metadata").path("chunk_index").asInt());
        assertEquals("method", row.path("metadata").path("modules").get(0).asText(),
                "页块必须继承主档的模块标签，否则模块过滤会漏掉全文证据");
        assertEquals("Real Paper", row.path("metadata").path("title").asText());
        assertTrue(row.path("embedding").asText().startsWith("["));
        assertEquals("LoRA fine-tuning details", row.path("content").asText());
    }

    @Test
    void 已存在的页块按doi页码分块号幂等跳过() {
        existingResponse = "[{\"doi\":\"10.1000/real\",\"page\":3,\"chunk_index\":0}]";
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        PaperPageService.ImportResult result = service.importPages(
                List.of(page(3, 0, "duplicate"), page(4, 0, "new page")), "zotero-pdf");

        assertEquals(1, result.inserted());
        assertEquals(1, result.skipped());
    }

    @Test
    void 主档不存在的DOI被当作孤儿数据跳过() {
        paperResponse = "[]";
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        PaperPageService.ImportResult result = service.importPages(
                List.of(page(1, 0, "orphan")), "zotero-pdf");
        assertEquals(0, result.inserted());
        assertEquals(1, result.skipped());
    }

    @Test
    void 脏数据与单次上限被安全拒绝() {
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        PaperPageService.ImportResult dirty = service.importPages(
                java.util.Arrays.asList(null, page(0, 0, "bad page"),
                        new PaperPageRecord("10.1000/real", "T", 1, 0, "  ")), "zotero-pdf");
        assertEquals(0, dirty.inserted());
        assertEquals(3, dirty.skipped());

        List<PaperPageRecord> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(page(1, i, "text"));
        }
        PaperPageService.ImportResult oversized = service.importPages(tooMany, "zotero-pdf");
        assertEquals(0, oversized.inserted());
        assertTrue(oversized.errors().get(0).contains("最多导入"));
    }

    @Test
    void 页级检索返回页码片段且SQL不拼接用户输入() {
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        List<PaperPageService.Evidence> evidences =
                service.searchEvidence("method", "LoRA fine-tuning", 5, "");

        assertEquals(1, evidences.size());
        assertEquals(3, evidences.get(0).page());
        assertEquals("10.1000/real", evidences.get(0).doi());
        assertTrue(evidences.get(0).snippet().contains("LoRA"));
        assertEquals(0.61, evidences.get(0).similarity(), 0.0001);

        String sql = requests.stream()
                .filter(r -> r.path().endsWith("/exec-pgsql"))
                .map(r -> extractSql(r.body()))
                .filter(s -> s.contains("1 - (embedding")).findFirst().orElse("");
        assertFalse(sql.contains("LoRA"), "查询文本只能作为参数化占位符传入，不能拼进 SQL");
        assertTrue(sql.contains("$1::vector"));
    }

    @Test
    void 模块命中不足时自动全库兜底补检且去重() throws Exception {
        firstSearchEmpty = true;
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        List<PaperPageService.Evidence> result =
                service.searchEvidence("method", "LoRA", 5, "");

        assertEquals(1, result.size(), "兜底检索应把全库命中的页证据补回来");
        List<String> searchBodies = requests.stream()
                .filter(r -> r.path().endsWith("/exec-pgsql"))
                .map(Captured::body)
                .filter(b -> extractSql(b).contains("1 - (embedding"))
                .toList();
        assertEquals(2, searchBodies.size(), "模块检索 + 全库兜底共两次参数化查询");
        String secondParams = MAPPER.readTree(searchBodies.get(1)).path("parameters").toString();
        assertTrue(secondParams.contains("\"general\""), "兜底请求必须把 module 放宽为 general");
    }

    @Test
    void 页码提示按DOI聚合并去重排序() {
        List<PaperPageService.Evidence> evidences = List.of(
                new PaperPageService.Evidence("10.1000/real", "T", 5, 0, "a", 0.6, List.of()),
                new PaperPageService.Evidence("10.1000/real", "T", 2, 0, "b", 0.5, List.of()),
                new PaperPageService.Evidence("10.1000/real", "T", 5, 1, "c", 0.4, List.of()),
                new PaperPageService.Evidence("10.2000/other", "O", 9, 0, "d", 0.3, List.of()));
        Map<String, Set<Integer>> hints = PaperPageService.pageHints(evidences);
        assertEquals(Set.of(2, 5), hints.get("10.1000/real"));
        assertEquals(Set.of(9), hints.get("10.2000/other"));
    }

    @Test
    void 统计与读取在网关故障时降级不抛异常() {
        failSql = true;
        PaperPageService service = new PaperPageService(rdb, embeddingModel);
        Map<String, Object> stats = service.stats();
        assertEquals(-1, stats.get("chunks"));
        assertTrue(service.searchEvidence("general", "anything", 5, "").isEmpty());
        assertTrue(service.readPages("10.1000/real", 3, 3).isEmpty());
    }

    @Test
    void 工具输出的JSON包含页码字段() throws Exception {
        String json = PaperPageService.toJson(
                List.of(new PaperPageService.Evidence("10.1000/real", "T", 7, 1,
                        "snippet text", 0.55, List.of("method"))),
                "note");
        JsonNode root = MAPPER.readTree(json);
        assertEquals(1, root.path("count").asInt());
        assertEquals(7, root.path("evidence").get(0).path("page").asInt());
        assertEquals(1, root.path("evidence").get(0).path("chunkIndex").asInt());
        assertEquals("snippet text", root.path("evidence").get(0).path("snippet").asText());
    }
}
