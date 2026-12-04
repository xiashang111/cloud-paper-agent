package com.yupi.yuaiagent.app;

import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;

import java.util.List;

/**
 * 一个 AI 应用的完整运行时契约：把「提示词 + 工具集 + 会话记忆 + 窗口大小 + 输出策略」
 * 收敛成一份可枚举、可替换的配置，而不是散落在 ChatClient 构造代码里。
 *
 * <p>这是本项目「配置驱动」的落点：新增一个应用不需要改模型链路，
 * 只需在 {@code AppProfileConfig} 里再注册一个 {@code AppProfile} Bean，
 * 并复用 {@link AppProfileRuntime#build} 装配 ChatClient 与工具。
 * 应用之间靠 {@code id} 隔离会话记忆（写入 chat_messages.app）。
 *
 * <p>刻意不做成通用平台：没有插件市场、没有动态脚本、没有运行时热加载，
 * 配置就是编译期可见的 Java 对象，避免过度抽象。
 */
public record AppProfile(
        String id,
        String displayName,
        String systemPrompt,
        List<Object> tools,
        ChatMemoryRepository chatMemoryRepository,
        int maxMessages,
        boolean citationAudit
) {

    public AppProfile {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("应用 id 不能为空");
        }
        if (displayName == null || displayName.isBlank()) {
            displayName = id;
        }
        if (systemPrompt == null) {
            systemPrompt = "";
        }
        if (tools == null) {
            tools = List.of();
        }
        if (chatMemoryRepository == null) {
            chatMemoryRepository = new InMemoryChatMemoryRepository();
        }
        if (maxMessages <= 0) {
            maxMessages = 20;
        }
    }

    /** 供单元测试 / 本地演示快速构造，不依赖 Spring 容器。 */
    public static AppProfile defaults(String id, String systemPrompt, List<Object> tools) {
        return new AppProfile(id, id, systemPrompt, tools,
                new InMemoryChatMemoryRepository(), 20, false);
    }
}
