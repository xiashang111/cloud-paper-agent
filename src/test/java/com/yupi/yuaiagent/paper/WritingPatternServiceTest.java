package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 表达写法启发的核心契约：输出的是文献原文里真实存在的句子，带 DOI 与 PDF 页码；
 * 没有证据时明确降级，绝不生成范文。
 */
class WritingPatternServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String ORIGINAL =
            "Prior work focuses on high-resource languages. "
                    + "However, little is known about low-resource languages in this setting. "
                    + "We propose a parameter-efficient approach. "
                    + "Compared with the baseline, our method achieves higher accuracy. "
                    + "These results show that the improvement is consistent across datasets.";

    private static PaperPageService.Evidence evidence(String text, List<String> moves) {
        return new PaperPageService.Evidence("10.1000/real", "Real Paper", 4, 0,
                text, 0.62, List.of("intro"), moves);
    }

    @Test
    void 按修辞功能返回真实原句且带页码() throws Exception {
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(anyString(), nullable(String.class), anyString(),
                anyInt(), anyString()))
                .thenReturn(List.of(evidence(ORIGINAL, WritingMove.inferList(ORIGINAL))));
        WritingPatternService service = new WritingPatternService(null, pages);

        WritingPatternService.PatternResult result =
                service.suggest("intro", "gap", "low-resource fine-tuning", 8);

        assertEquals("OK", result.status());
        assertEquals(1, result.cards().size(), "指定了 gap 只应出一张卡");
        WritingPatternService.PatternCard card = result.cards().get(0);
        assertEquals("gap", card.move());
        assertFalse(card.hint().isBlank());
        assertEquals(1, card.examples().size());
        WritingPatternService.PatternExample ex = card.examples().get(0);
        assertTrue(ex.sentence().contains("little is known"));
        assertTrue(ORIGINAL.contains(ex.sentence()), "句式必须逐字来自原文");
        assertEquals(4, ex.page());
        assertEquals("10.1000/real", ex.doi());
        assertEquals(1, card.paperCount());
        assertEquals(1, result.evidenceCount());

        JsonNode json = MAPPER.readTree(WritingPatternService.toJson(result));
        assertEquals("OK", json.path("status").asText());
        assertEquals(4, json.path("cards").get(0).path("examples").get(0).path("page").asInt());
        assertFalse(json.has("instruction"), "成功结果不应带降级指令");
    }

    @Test
    void general模式给出多张修辞卡片() {
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(anyString(), nullable(String.class), anyString(),
                anyInt(), anyString()))
                .thenReturn(List.of(evidence(ORIGINAL, WritingMove.inferList(ORIGINAL))));
        WritingPatternService service = new WritingPatternService(pages);

        WritingPatternService.PatternResult result =
                service.suggest("general", "general", "low-resource", 8);

        assertEquals("OK", result.status());
        assertTrue(result.cards().size() >= 3,
                "原文含 gap/contribution/comparison/result 信号，应给出多张写法卡片");
        assertTrue(result.cards().stream().anyMatch(c -> c.move().equals("gap")));
        assertTrue(result.cards().stream().anyMatch(c -> c.move().equals("result")));
        assertTrue(result.cards().stream().allMatch(c -> !c.examples().isEmpty()));
    }

    @Test
    void 无页块证据时降级且明确禁止编造句式() throws Exception {
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(anyString(), nullable(String.class), anyString(),
                anyInt(), anyString())).thenReturn(List.of());
        WritingPatternService service = new WritingPatternService(pages);

        WritingPatternService.PatternResult result = service.suggest("intro", "gap", "topic", 8);

        assertEquals("NO_SOURCE", result.status());
        assertTrue(result.cards().isEmpty());
        JsonNode json = MAPPER.readTree(WritingPatternService.toJson(result));
        assertTrue(json.path("instruction").asText().contains("不要编造"));
    }

    @Test
    void 空主题与索引不可用时安全降级() {
        WritingPatternService service = new WritingPatternService((PaperPageService) null);
        assertEquals("EMPTY_TOPIC", service.suggest("intro", "gap", "  ", 8).status());
        assertEquals("UNAVAILABLE", service.suggest("intro", "gap", "topic", 8).status());
    }
}
