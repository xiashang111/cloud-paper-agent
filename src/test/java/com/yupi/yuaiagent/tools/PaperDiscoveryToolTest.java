package com.yupi.yuaiagent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 论文发现工具的可靠性契约测试。
 *
 * <p>用 JDK 内置 HttpServer 做本地 stub，不依赖外网、不需要 API Key、不受共享出口 IP 限流影响。
 */
class PaperDiscoveryToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger hits = new AtomicInteger();
    private volatile int status = 200;
    private volatile String body = "{}";

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/works", exchange -> {
            hits.incrementAndGet();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private PaperDiscoveryTool tool() {
        // 两个源都指向本地 stub，且超时很短，保证测试秒级结束
        return new PaperDiscoveryTool(baseUrl, baseUrl, "", "", 2, 5);
    }

    // ===== 1. 限流时：降级、不抛异常、明确禁止编造文献 =====

    @Test
    void 双源限流时返回降级说明且不抛异常() throws Exception {
        status = 429;
        body = "{\"error\":\"Rate limit exceeded\"}";

        String result = assertDoesNotThrow(() -> tool().discoverPapers("retrieval augmented generation", 3));

        JsonNode json = MAPPER.readTree(result);
        assertEquals("unavailable", json.path("status").asText());
        assertEquals(0, json.path("count").asInt());
        assertTrue(json.path("instruction").asText().contains("不要编造"));
        // 429 不重试：每个源只请求一次，共 2 次
        assertEquals(2, hits.get(), "429 应立即切源而不是重试放大限流");
    }

    // ===== 2. 正常时：结构化文献卡片、字段裁剪、未入库声明 =====

    @Test
    void 主源成功时返回文献卡片且不再请求备源() throws Exception {
        status = 200;
        body = """
                {"results":[{
                  "doi":"https://doi.org/10.1000/xyz",
                  "title":"Retrieval-Augmented Generation for Knowledge-Intensive NLP Tasks",
                  "publication_year":2020,
                  "cited_by_count":12345,
                  "authorships":[
                    {"author":{"display_name":"Patrick Lewis"}},
                    {"author":{"display_name":"Ethan Perez"}}
                  ],
                  "abstract_inverted_index":{
                    "Large":[0],"language":[1],"models":[2],"are":[3],"strong":[4]
                  },
                  "open_access":{"oa_url":"https://oa.example/pdf"},
                  "primary_location":{"landing_page_url":"https://arxiv.org/abs/2005.11401"}
                }]}
                """;

        String result = tool().discoverPapers("RAG", 1);
        JsonNode json = MAPPER.readTree(result);

        assertEquals(1, json.path("count").asInt());
        assertTrue(json.path("note").asText().contains("未写入我的文献库"));
        JsonNode paper = json.path("papers").get(0);
        assertEquals("OpenAlex", paper.path("source").asText());
        assertEquals(2020, paper.path("year").asInt());
        assertEquals(12345, paper.path("citations").asInt());
        assertEquals("Large language models are strong", paper.path("abstractSnippet").asText());
        assertEquals("https://oa.example/pdf", paper.path("oaPdfUrl").asText());
        assertEquals(1, hits.get(), "主源有结果时不应再请求备源");
        assertTrue(json.path("warnings").isMissingNode(), "成功路径不应带降级告警");
    }

    // ===== 3. 主源返回空结果时应回落到备源 =====

    @Test
    void 主源空结果时自动切到备源() throws Exception {
        status = 200;
        body = """
                {"message":{"items":[{
                  "DOI":"10.5555/crossref.1",
                  "title":["A Survey of Academic Writing Assistants"],
                  "author":[{"given":"Ada","family":"Lovelace"}],
                  "published":{"date-parts":[[2023, 6]]},
                  "abstract":"<jats:p>We <jats:italic>survey</jats:italic> recent tools.</jats:p>",
                  "is-referenced-by-count":42,
                  "URL":"https://doi.org/10.5555/crossref.1"
                }]}}
                """;

        // 让主源返回空结果，备源返回 Crossref 结构：按调用次数切换响应体
        final String crossrefBody = body;
        AtomicInteger call = new AtomicInteger();
        server.removeContext("/works");
        server.createContext("/works", exchange -> {
            hits.incrementAndGet();
            String payload = call.getAndIncrement() == 0 ? "{\"results\":[]}" : crossrefBody;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });

        String result = tool().discoverPapers("academic writing", 2);
        JsonNode json = MAPPER.readTree(result);

        assertEquals(2, hits.get(), "主源空结果应触发备源");
        assertEquals(1, json.path("count").asInt());
        assertEquals("Crossref", json.path("papers").get(0).path("source").asText());
        assertEquals(2023, json.path("papers").get(0).path("year").asInt());
        assertFalse(json.path("papers").get(0).path("abstractSnippet").asText().contains("<jats:"),
                "Crossref 摘要应去除 JATS 标签");
    }

    // ===== 4. 参数边界 =====

    @Test
    void 参数越界与空值被安全处理() throws Exception {
        status = 200;
        body = "{\"results\":[]}";

        String empty = tool().discoverPapers("   ", 3);
        assertTrue(empty.contains("检索关键词为空或过长"));

        String tooMany = tool().discoverPapers("RAG", 999);
        assertNotNull(tooMany);
        assertFalse(tooMany.isBlank());

        String nullLimit = tool().discoverPapers("RAG", null);
        assertNotNull(nullLimit);
    }

    // ===== 5. 纯解析逻辑 =====

    @Test
    void 倒排索引按位置还原摘要() throws Exception {
        JsonNode inv = MAPPER.readTree("{\"world\":[1],\"Hello\":[0]}");
        assertEquals("Hello world", PaperDiscoveryTool.restoreAbstract(inv));
        assertEquals("", PaperDiscoveryTool.restoreAbstract(MAPPER.readTree("{}")));
    }

    @Test
    void limit上限被强制裁剪() throws Exception {
        StringBuilder sb = new StringBuilder("{\"results\":[");
        for (int i = 0; i < 20; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"title\":\"Paper ").append(i).append("\",\"publication_year\":2024}");
        }
        sb.append("]}");
        JsonNode root = MAPPER.readTree(sb.toString());

        List<PaperDiscoveryTool.PaperCard> cards = PaperDiscoveryTool.parseOpenAlex(root, 10);
        assertEquals(10, cards.size(), "单次最多返回 10 条，避免 token 爆炸");
    }
}
