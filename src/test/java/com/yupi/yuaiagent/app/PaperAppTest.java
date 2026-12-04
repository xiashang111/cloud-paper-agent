package com.yupi.yuaiagent.app;

import com.yupi.yuaiagent.tools.PaperDiscoveryTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 装配层验证：确认 @Tool 注解能被 Spring AI 正确解析成工具定义，
 * 且 PaperApp 不依赖任何 MCP / 远程服务即可完成构造。
 *
 * <p>不启动 Spring 上下文、不连接大模型、不连云端数据库，
 * 因此不受共享出口 IP 限流影响。
 */
class PaperAppTest {

    @Test
    void 工具定义可被正确解析且不引发Bean装配歧义() {
        PaperDiscoveryTool tool = new PaperDiscoveryTool(
                "https://api.openalex.org", "https://api.crossref.org", "", "", 6, 5);

        ToolCallback[] callbacks = ToolCallbacks.from(tool);
        assertEquals(1, callbacks.length, "当前论文助手只暴露 discoverPapers 一个工具");
        assertEquals("discoverPapers", callbacks[0].getToolDefinition().name());

        String schema = callbacks[0].getToolDefinition().inputSchema();
        assertTrue(schema.contains("query"), "参数 schema 应包含 query");
        assertTrue(schema.contains("limit"), "参数 schema 应包含 limit");
    }

    @Test
    void PaperApp可独立构造且不需要MCP() {
        ChatModel chatModel = mock(ChatModel.class);
        PaperDiscoveryTool tool = new PaperDiscoveryTool(
                "https://api.openalex.org", "https://api.crossref.org", "", "", 6, 5);

        assertDoesNotThrow(() -> new PaperApp(chatModel, tool));
    }
}
