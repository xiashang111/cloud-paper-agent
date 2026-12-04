package com.yupi.yuaiagent.app;

import com.yupi.yuaiagent.tools.PaperDiscoveryTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.model.ChatModel;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 配置驱动验证：同一套装配器能装出不同应用，差异全部来自 AppProfile。
 * 不启动 Spring 上下文、不调用大模型。
 */
class AppProfileTest {

    private static PaperDiscoveryTool discoveryTool() {
        return new PaperDiscoveryTool(
                "https://api.openalex.org", "https://api.crossref.org", "", "", 6, 5);
    }

    @Test
    void 缺省值在构造时补全() {
        AppProfile profile = AppProfile.defaults("paper", "提示词", List.of(discoveryTool()));
        assertEquals("paper", profile.id());
        assertEquals(20, profile.maxMessages());
        assertFalse(profile.citationAudit());
        assertInstanceOf(InMemoryChatMemoryRepository.class, profile.chatMemoryRepository());
    }

    @Test
    void 同一装配器可装出两个不同应用() {
        ChatModel chatModel = mock(ChatModel.class);
        AppProfile paper = new AppProfile("paper", "论文助手", "提示词A",
                List.of(discoveryTool()), new InMemoryChatMemoryRepository(), 20, true);
        AppProfile notes = new AppProfile("notes", "笔记助手", "提示词B",
                List.of(), new InMemoryChatMemoryRepository(), 12, false);

        AppProfileRuntime.Runtime paperRuntime = AppProfileRuntime.build(chatModel, paper);
        AppProfileRuntime.Runtime notesRuntime = AppProfileRuntime.build(chatModel, notes);

        assertNotNull(paperRuntime.chatClient());
        assertNotNull(notesRuntime.chatClient());
        assertEquals(1, paperRuntime.toolCallbacks().length);
        assertEquals("discoverPapers", paperRuntime.toolCallbacks()[0].getToolDefinition().name());
        assertEquals(0, notesRuntime.toolCallbacks().length, "无工具应用也能正常装配");
    }

    @Test
    void 应用id不可为空() {
        assertThrows(IllegalArgumentException.class, () -> new AppProfile(
                "  ", "x", "y", List.of(), null, 20, false));
    }

    @Test
    void PaperApp仍可用便利构造器独立构造() {
        assertDoesNotThrow(() -> new PaperApp(mock(ChatModel.class), discoveryTool()));
    }
}
