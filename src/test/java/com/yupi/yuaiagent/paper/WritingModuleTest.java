package com.yupi.yuaiagent.paper;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 写作模块推断与容错测试，不依赖网络与 Spring 上下文。 */
class WritingModuleTest {

    @Test
    void 综述类文献推断为相关工作与引言() {
        Set<String> modules = WritingModule.infer("LLM某领域相关综述",
                "A Survey of Large Language Models", "");
        assertTrue(modules.contains("related_work"));
        assertTrue(modules.contains("intro"));
    }

    @Test
    void 评估类文献推断为实验() {
        Set<String> modules = WritingModule.infer("PLM评估", "Benchmark evaluation dataset", "");
        assertTrue(modules.contains("experiment"));
    }

    @Test
    void 方法类文献推断为方法() {
        Set<String> modules = WritingModule.infer("fine-tune", "LoRA fine-tuning method", "");
        assertTrue(modules.contains("method"));
    }

    @Test
    void 兜底标签始终存在避免漏检() {
        assertTrue(WritingModule.infer("").contains("general"));
        assertTrue(WritingModule.infer("量子引力拓扑").contains("general"));
    }

    @Test
    void 未知模块名安全退化为general() {
        assertEquals(WritingModule.GENERAL, WritingModule.from("不存在的模块"));
        assertEquals(WritingModule.GENERAL, WritingModule.from(null));
        assertEquals(WritingModule.METHOD, WritingModule.from("METHOD"));
    }
}
