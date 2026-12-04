package com.yupi.yuaiagent.paper;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 分级检索编排：两级只用两次 embedding，一级结果通过重排影响二级，不做硬过滤。 */
class CascadeRetrieverTest {

    private static PaperLibraryService.PaperCard card(String doi) {
        return new PaperLibraryService.PaperCard(doi, "T", List.of(), 2024, null,
                null, List.of("intro"), List.of(), null, null, 0.6);
    }

    private static PaperPageService.Evidence evidence(String doi, double similarity) {
        return new PaperPageService.Evidence(doi, "T", 3, 0, "snippet",
                similarity, List.of("intro"), List.of("general", "gap"));
    }

    @Test
    void 聚焦文献的页块排在前面但不丢弃其他证据() {
        List<PaperPageService.Evidence> input = List.of(
                evidence("10.2000/other", 0.70), evidence("10.1000/real", 0.61));
        List<PaperPageService.Evidence> out =
                CascadeRetriever.reorderByFocus(input, Set.of("10.1000/real"));
        assertEquals(2, out.size());
        assertEquals("10.1000/real", out.get(0).doi());
        assertEquals("10.2000/other", out.get(1).doi());
        assertEquals(input, CascadeRetriever.reorderByFocus(input, Set.of()),
                "一级没有结果时不改变二级的向量排序");
    }

    @Test
    void 编排器串联两级并产出可观测轨迹() {
        PaperLibraryService library = mock(PaperLibraryService.class);
        when(library.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(card("10.1000/real")));
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(anyString(), nullable(String.class), anyString(),
                anyInt(), anyString()))
                .thenReturn(List.of(evidence("10.2000/other", 0.7),
                        evidence("10.1000/real", 0.6)));

        CascadeRetriever.CascadeResult result = new CascadeRetriever(library, pages)
                .retrieve("intro", "gap", "low-resource", 5, 8);

        assertEquals(1, result.papers().size());
        assertEquals(2, result.evidences().size());
        assertEquals("10.1000/real", result.evidences().get(0).doi());
        assertTrue(result.trace().contains("L1 文献级 1 篇"));
        assertTrue(result.trace().contains("L2 页块级 2 块"));
        assertTrue(result.trace().contains("聚焦文献 1 块"));
        assertTrue(result.trace().contains("L3 move=gap"));
    }

    @Test
    void 一级检索失败时二级全库检索仍可用() {
        PaperLibraryService library = mock(PaperLibraryService.class);
        when(library.search(anyString(), anyString(), anyInt()))
                .thenThrow(new RuntimeException("stub failure"));
        PaperPageService pages = mock(PaperPageService.class);
        when(pages.searchEvidence(anyString(), nullable(String.class), anyString(),
                anyInt(), anyString()))
                .thenReturn(List.of(evidence("10.2000/other", 0.7)));

        CascadeRetriever.CascadeResult result = new CascadeRetriever(library, pages)
                .retrieve("method", null, "topic", 5, 8);

        assertTrue(result.papers().isEmpty());
        assertEquals(1, result.evidences().size(), "一级失败不能让整条检索链断掉");
        assertTrue(result.trace().contains("L1 文献级 0 篇"));
    }

    @Test
    void 页级索引未启用时只跑一级() {
        PaperLibraryService library = mock(PaperLibraryService.class);
        when(library.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(card("10.1000/real")));
        CascadeRetriever.CascadeResult result =
                new CascadeRetriever(library, null).retrieve("intro", null, "topic", 5, 8);
        assertEquals(1, result.papers().size());
        assertTrue(result.evidences().isEmpty());
    }
}
