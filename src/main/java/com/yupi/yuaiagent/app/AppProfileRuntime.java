package com.yupi.yuaiagent.app;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

/**
 * 可复用的应用装配器：任何 {@link AppProfile} 都通过这里变成 ChatClient + 工具集。
 *
 * <p>把这段从 PaperApp 里抽出来，是为了让「换个配置就是另一个应用」有具体承载：
 * 第二个应用复用同一个 build 方法，差异全部来自 AppProfile，而不是复制一遍
 * ChatClient.builder / Advisor / ToolCallbacks 的样板代码。
 */
public final class AppProfileRuntime {

    private AppProfileRuntime() {
    }

    public record Runtime(ChatClient chatClient, ToolCallback[] toolCallbacks) {
    }

    public static Runtime build(ChatModel chatModel, AppProfile profile) {
        MessageWindowChatMemory chatMemory = MessageWindowChatMemory.builder()
                .chatMemoryRepository(profile.chatMemoryRepository())
                .maxMessages(profile.maxMessages())
                .build();
        ChatClient chatClient = ChatClient.builder(chatModel)
                .defaultSystem(profile.systemPrompt())
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build())
                .build();
        ToolCallback[] callbacks = profile.tools().isEmpty()
                ? new ToolCallback[0]
                : ToolCallbacks.from(profile.tools().toArray());
        return new Runtime(chatClient, callbacks);
    }
}
