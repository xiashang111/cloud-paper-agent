package com.yupi.yuaiagent.paper;

import com.sun.net.httpserver.HttpServer;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 草稿组装逻辑测试：不调用大模型、不连外网，
 * 重点验证「模型编造的 DOI 不会进入引用列表与导出文本」这条契约。
 */
class WritingDraftServiceTest {

    private static final String ROWS = """
            [{"doi":"10.1000/real","title":"Real Paper","authors":["A. Author"],
              "year":2023,"venue":"Journal of Tests","url":"",
              "citation_key":"Author2023","item_type":"journalArticle"}]
            """;

    private HttpServer server;
    private CitationVerifier verifier;
    private WritingDraftService service;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/rdb/exec-pgsql", exchange -> {
            byte[] body = ROWS.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rdb";
        verifier = new CitationVerifier(new CloudBaseRdbClient(base, "stub-key"));
        service = new WritingDraftService(mock(PaperLibraryService.class), verifier,
                mock(ChatModel.class));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void 编造的DOI被剔除且导出文本只含库内真实文献() {
        List<WritingDraftService.Paragraph> paragraphs = List.of(
                new WritingDraftService.Paragraph("方法", "本段引用了真实文献与一个编造文献。",
                        List.of("10.1000/real", "10.9999/fabricated")),
                new WritingDraftService.Paragraph("讨论", "无引用段落。", List.of()));

        WritingDraftService.DraftResult result = service.assemble(
                WritingModule.METHOD, "模型微调", List.of(), paragraphs, false, List.of());

        assertEquals("OK", result.status());
        assertEquals(1, result.citations().size());
        assertEquals(1, result.citations().get(0).index());
        assertEquals("10.1000/real", result.citations().get(0).doi());
        assertEquals(List.of("10.9999/fabricated"), result.rejectedDois());
        assertEquals(List.of("10.1000/real"), result.paragraphs().get(0).doiRefs());
        assertTrue(result.paragraphs().get(1).doiRefs().isEmpty());
        assertTrue(result.bibtex().contains("10.1000/real"));
        assertFalse(result.bibtex().contains("10.9999/fabricated"));
        assertTrue(result.markdown().contains("[1]"));
        assertTrue(result.note().contains("已剔除 1 个"));
    }

    @Test
    void 空主题不触发检索也不生成正文() {
        WritingDraftService.DraftResult result = service.generate("method", "  ", null);
        assertEquals("EMPTY_TOPIC", result.status());
        assertTrue(result.paragraphs().isEmpty());
        assertTrue(result.bibtex().isEmpty());
    }

    @Test
    void 校验服务不可用时明确提示不要引用() {
        WritingDraftService degraded = new WritingDraftService(
                mock(PaperLibraryService.class), CitationVerifier.noop(), mock(ChatModel.class));
        WritingDraftService.DraftResult result = degraded.assemble(
                WritingModule.INTRO, "背景", List.of(),
                List.of(new WritingDraftService.Paragraph("引言", "正文", List.of("10.1000/real"))),
                false, List.of());
        assertTrue(result.citations().isEmpty());
        assertTrue(result.note().contains("数据库暂不可用"));
        assertTrue(result.note().contains("请勿直接引用"));
        assertTrue(result.paragraphs().get(0).doiRefs().isEmpty());
    }

    @Test
    void 页级证据把页码确定性注入引用卡片与导出文本() {
        List<PaperPageService.Evidence> evidences = List.of(
                new PaperPageService.Evidence("10.1000/real", "Real Paper", 3, 0,
                        "LoRA fine-tuning details", 0.61, List.of("method")),
                new PaperPageService.Evidence("10.1000/real", "Real Paper", 7, 1,
                        "Evaluation results", 0.52, List.of("method")));
        Map<String, Set<Integer>> hints = PaperPageService.pageHints(evidences);

        WritingDraftService.DraftResult result = service.assemble(
                WritingModule.METHOD, "模型微调", List.of(),
                List.of(new WritingDraftService.Paragraph("方法", "正文", List.of("10.1000/real"))),
                false, List.of(), hints, evidences);

        assertEquals(List.of(3, 7), result.citations().get(0).pages());
        assertTrue(result.bibtex().contains("pages   = {3, 7}"));
        assertTrue(result.markdown().contains("PDF p. 3, 7"));
        assertEquals(2, result.evidenceCount());
        assertEquals(3, result.evidence().get(0).page());
        assertTrue(result.note().contains("2 条带页码"));
    }

    @Test
    void 模型不可用时仍返回可核验的参考文献列表() {
        WritingDraftService.DraftResult result = service.assemble(
                WritingModule.DISCUSSION, "局限", List.of(), List.of(), true,
                List.of("10.1000/real", "10.9999/fabricated"));
        assertEquals("LLM_UNAVAILABLE", result.status());
        assertTrue(result.paragraphs().isEmpty());
        assertTrue(result.note().contains("未生成正文"));
        assertEquals(1, result.citations().size(), "降级时仍应给出库内真实文献");
        assertTrue(result.bibtex().contains("10.1000/real"));
        assertEquals(List.of("10.9999/fabricated"), result.rejectedDois());
    }
}
