package com.yupi.yuaiagent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yupi.yuaiagent.paper.PaperLibraryService;
import com.yupi.yuaiagent.paper.PaperPageService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具集的安全与降级契约：写操作不进 Agent 工具集、DOI 过滤失败自动放宽、
 * 无证据时明确禁止编造页码。全部离线，mock 掉云端服务。
 */
class PaperLibraryToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static PaperPageService.Evidence evidence() {
        return new PaperPageService.Evidence("10.1000/real", "Real Paper", 4, 0,
                "We fine-tune with LoRA on page four.", 0.71, List.of("method"));
    }

    @Test
    void 写操作不暴露为工具而页级只读工具都在() {
        PaperLibraryTool tool = new PaperLibraryTool(
                mock(PaperLibraryService.class), mock(PaperPageService.class));
        ToolCallback[] callbacks = ToolCallbacks.from(tool);
        Set<String> names = Arrays.stream(callbacks)
                .map(c -> c.getToolDefinition().name())
                .collect(Collectors.toSet());

        assertTrue(names.contains("searchPaperPages"));
        assertTrue(names.contains("readPaperPage"));
        assertTrue(names.contains("searchLibrary"));
        assertTrue(names.contains("readPaperDetail"));
        assertFalse(names.contains("importPapers"),
                "入库必须走带 X-Admin-Token 的 HTTP 接口，不能让模型通过对话自行写库");
    }

    @Test
    void 指定DOI未命中时自动放宽为全库检索并如实说明() throws Exception {
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(eq("method"), eq("LoRA"), eq(5), eq("10.9999/public")))
                .thenReturn(List.of());
        when(pages.searchEvidence(eq("method"), eq("LoRA"), eq(5), eq("")))
                .thenReturn(List.of(evidence()));

        PaperLibraryTool tool = new PaperLibraryTool(mock(PaperLibraryService.class), pages);
        String json = tool.searchPaperPages("method", "LoRA", 5, "10.9999/public");
        var root = MAPPER.readTree(json);
        assertEquals(1, root.path("count").asInt());
        assertEquals(4, root.path("evidence").get(0).path("page").asInt());
        assertTrue(root.path("note").asText().contains("已自动改为全库检索"));
        assertTrue(root.path("note").asText().contains("不要把这个 DOI 当作库内文献引用"));
    }

    @Test
    void 无页级证据时明确禁止编造页码或原文() throws Exception {
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(eq("method"), eq("LoRA"), eq(5), eq("")))
                .thenReturn(List.of());

        PaperLibraryTool tool = new PaperLibraryTool(mock(PaperLibraryService.class), pages);
        String json = tool.searchPaperPages("method", "LoRA", 5, "");
        var root = MAPPER.readTree(json);
        assertEquals(0, root.path("count").asInt());
        assertEquals("unavailable", root.path("status").asText());
        String instruction = root.path("instruction").asText();
        assertTrue(instruction.contains("页码"));
        assertTrue(instruction.contains("禁止根据期刊卷期页码推测"));
    }
}
