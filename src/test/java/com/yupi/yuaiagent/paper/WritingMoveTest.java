package com.yupi.yuaiagent.paper;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 修辞功能标签规则：可解释、可复现，且不能像早期模块规则那样被泛词污染。 */
class WritingMoveTest {

    @Test
    void 信号短语命中对应修辞动作且允许多标签() {
        Set<String> moves = WritingMove.infer(
                "However, little is known about this setting. "
                        + "We propose a new approach. Compared with the baseline, "
                        + "it achieves a higher score.");
        assertTrue(moves.contains("gap"));
        assertTrue(moves.contains("contribution"));
        assertTrue(moves.contains("comparison"));
        assertTrue(moves.contains("result"));
        assertTrue(moves.contains("general"), "general 始终作为不过滤兜底");
    }

    @Test
    void 泛词不会把每段都标成方法() {
        Set<String> moves = WritingMove.infer(
                "This model uses a standard method and a common architecture for training.");
        assertFalse(moves.contains("method"),
                "裸 model / method / architecture 不能触发 method 标签，否则过滤形同虚设");
        assertEquals(Set.of("general"), moves);
    }

    @Test
    void 单纯转折句不会被误标为研究空白() {
        Set<String> moves = WritingMove.infer(
                "However, we fixed the batch size to 64 and the learning rate to 1e-4.");
        assertFalse(moves.contains("gap"),
                "裸 However 只是转折，不是研究空白；误标会让句式卡片给出错误示范");
    }

    @Test
    void 未知move统一降级为general() {
        assertEquals(WritingMove.GENERAL, WritingMove.from(null));
        assertEquals(WritingMove.GENERAL, WritingMove.from("not-a-move"));
        assertEquals(WritingMove.LIMITATION, WritingMove.from(" Limitation "));
        assertFalse(WritingMove.GENERAL.isSpecific());
        assertTrue(WritingMove.GAP.isSpecific());
    }

    @Test
    void 抽取的句子必须来自原文且带信号词() {
        String text = "Prior work focuses on English corpora. "
                + "However, little is known about low-resource languages in this setting. "
                + "We evaluate on three datasets and report the results below.";
        List<String> sentences = WritingMove.signalSentences(text, WritingMove.GAP, 3);
        assertEquals(1, sentences.size());
        assertTrue(sentences.get(0).contains("little is known"));
        assertTrue(text.contains(sentences.get(0)), "句式必须是原文摘录，不能生成新句子");
        assertTrue(WritingMove.signalSentences(text, WritingMove.GENERAL, 3).isEmpty());
    }

    @Test
    void 空文本与未知输入安全降级() {
        assertEquals(Set.of("general"), WritingMove.infer(null));
        assertEquals(Set.of("general"), WritingMove.infer("   "));
        assertTrue(WritingMove.signalSentences(null, WritingMove.GAP, 3).isEmpty());
        assertTrue(WritingMove.signalSentences("short", WritingMove.GAP, 3).isEmpty());
    }

    @Test
    void 枚举覆盖七类具体动作且都有中文写法建议() {
        assertEquals(8, WritingMove.all().size());
        long specific = WritingMove.all().stream().filter(WritingMove::isSpecific).count();
        assertEquals(7, specific);
        for (WritingMove move : WritingMove.all()) {
            assertFalse(move.code().isBlank());
            assertFalse(move.label().isBlank());
            assertFalse(move.hint().isBlank());
        }
    }
}
