package com.yupi.yuaiagent.paper;

import com.sun.net.httpserver.HttpServer;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引用溯源测试：用 JDK 内置 HttpServer 做 SQL 网关 stub，
 * 不依赖外网、不需要 CloudBase Key。
 */
class CitationVerifierTest {

    private static final String ROWS = """
            [{"doi":"10.1000/real","title":"Real Paper: A & B_test",
              "authors":["A. Author","B. Author"],"year":2023,
              "venue":"Journal of Tests","url":"https://example.org/p",
              "citation_key":"Author2023","item_type":"journalArticle"}]
            """;

    private HttpServer server;
    private CloudBaseRdbClient rdb;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/rdb/exec-pgsql", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            // 页级索引覆盖查询单独返回页数，避免把主档行误当成统计结果
            String response = request.contains("paper_page")
                    ? "[{\"doi\":\"10.1000/real\",\"pages\":12}]" : ROWS;
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rdb";
        rdb = new CloudBaseRdbClient(base, "stub-key");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void 能从文本提取DOI并去掉前缀与句尾标点() {
        String text = "见 https://doi.org/10.1000/real. 以及 (10.2000/other), 再重复 10.1000/real。";
        List<String> dois = CitationVerifier.extractDois(text);
        assertEquals(List.of("10.1000/real", "10.2000/other"), dois);
    }

    @Test
    void Markdown反引号包裹的DOI不会被误判为未核实() {
        String text = "见 [`10.1000/real`](https://doi.org/10.1000/real), 以及 `10.2000/other`。";
        List<String> dois = CitationVerifier.extractDois(text);
        assertEquals(List.of("10.1000/real", "10.2000/other"), dois);

        CitationVerifier verifier = new CitationVerifier(rdb);
        CitationVerifier.Verification v = verifier.verify(dois);
        assertEquals(1, v.citations().size(), "真实 DOI 必须命中库内记录");
        assertEquals(List.of("10.2000/other"), v.rejected());
    }

    @Test
    void 库内真实DOI通过校验幻觉DOI被剔除() {
        CitationVerifier verifier = new CitationVerifier(rdb);
        CitationVerifier.Verification v = verifier.verify(
                List.of("10.1000/real", "10.9999/fabricated"));
        assertTrue(v.available());
        assertEquals(1, v.citations().size());
        assertEquals("10.1000/real", v.citations().get(0).doi());
        assertEquals(2023, v.citations().get(0).year());
        assertEquals(List.of("10.9999/fabricated"), v.rejected());
    }

    @Test
    void BibTeX由数据库元数据确定性生成且转义特殊字符() {
        CitationVerifier verifier = new CitationVerifier(rdb);
        CitationVerifier.Verification v = verifier.verify(List.of("10.1000/real"));
        String bib = verifier.bibtex(v.citations());
        assertTrue(bib.startsWith("@article{Author2023,"));
        assertTrue(bib.contains("A. Author and B. Author"));
        assertTrue(bib.contains("10.1000/real"));
        assertTrue(bib.contains("A \\& B\\_test"), "BibTeX 特殊字符必须转义");
    }

    @Test
    void Markdown引用列表带编号与DOI链接() {
        CitationVerifier verifier = new CitationVerifier(rdb);
        CitationVerifier.Verification v = verifier.verify(List.of("10.1000/real"));
        String md = verifier.markdown(v.citations());
        assertTrue(md.startsWith("[1] "));
        assertTrue(md.contains("https://doi.org/10.1000/real"));
    }

    @Test
    void 数据库不可用时降级且明确标注() {
        CitationVerifier verifier = CitationVerifier.noop();
        CitationVerifier.Verification v = verifier.verify(List.of("10.1000/real"));
        assertFalse(v.available());
        assertTrue(v.citations().isEmpty());
        assertEquals(1, v.rejected().size());
        assertTrue(verifier.auditJson("见 10.1000/real").contains("\"available\":false"));
    }

    @Test
    void 页码由服务端证据注入并写进BibTeX与Markdown() {
        CitationVerifier verifier = new CitationVerifier(rdb);
        Map<String, Set<Integer>> hints = Map.of("10.1000/real",
                new java.util.LinkedHashSet<>(List.of(5, 3, 5)));
        CitationVerifier.Verification v = verifier.verify(List.of("10.1000/real"), hints);

        assertEquals(List.of(3, 5), v.citations().get(0).pages(), "页码须升序去重，不来自模型输出");
        String bib = verifier.bibtex(v.citations());
        assertTrue(bib.contains("pages   = {3, 5}"), "BibTeX 必须带 pages 字段");
        String md = verifier.markdown(v.citations());
        assertTrue(md.contains("PDF p. 3, 5"), "Markdown 必须标注物理页码");
    }

    @Test
    void SSE核验块标注页码与全文索引覆盖页数() throws Exception {
        CitationVerifier verifier = new CitationVerifier(rdb);
        String json = verifier.auditJson("见 10.1000/real",
                Map.of("10.1000/real", Set.of(3)));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        assertEquals(1, node.path("verifiedCount").asInt());
        assertEquals(3, node.path("citations").get(0).path("pages").get(0).asInt());
        assertEquals(12, node.path("citations").get(0).path("pageCount").asInt());
    }

    @Test
    void 无页码证据时导出文本不出现p标记() {
        CitationVerifier verifier = new CitationVerifier(rdb);
        CitationVerifier.Verification v = verifier.verify(List.of("10.1000/real"));
        assertTrue(v.citations().get(0).pages().isEmpty());
        assertFalse(verifier.bibtex(v.citations()).contains("pages"));
        assertFalse(verifier.markdown(v.citations()).contains("p. "));
    }

    @Test
    void 空输入不发起查询() {
        CitationVerifier verifier = new CitationVerifier(rdb);
        CitationVerifier.Verification v = verifier.verify(List.of());
        assertTrue(v.available());
        assertTrue(v.citations().isEmpty());
        assertTrue(v.rejected().isEmpty());
    }
}
