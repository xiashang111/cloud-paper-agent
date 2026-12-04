package com.yupi.yuaiagent.app;

import com.yupi.yuaiagent.paper.CitationVerifier;
import com.yupi.yuaiagent.paper.WritingModule;
import com.yupi.yuaiagent.tools.PaperDiscoveryTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 论文助手：一份 {@link AppProfile} 加一点论文场景特有的模块上下文。
 *
 * <p>提示词基底、工具集、会话记忆、窗口大小、引用核验开关全部来自 AppProfile，
 * ChatClient 与工具由 {@link AppProfileRuntime#build} 统一装配。
 * 这个类只保留两件论文场景独有的事：把写作模块注入系统提示词、在回答末尾追加引用核验块。
 *
 * <p>与 LoveApp / YuManus 完全独立，不共用 allTools，也不挂 RAG Advisor：
 * 文献检索由模型通过 Tool Calling 自主决定。
 */
@Component
@Slf4j
public class PaperApp {

    public static final String CITATION_AUDIT_PREFIX = "[[CITATION_AUDIT]]";
    public static final String CITATION_AUDIT_SUFFIX = "[[/CITATION_AUDIT]]";

    private static final String EMPTY_AUDIT =
            "{\"available\":false,\"verifiedCount\":0,\"rejectedCount\":0,"
                    + "\"citations\":[],\"rejected\":[]}";

    private final AppProfile profile;
    private final ChatClient chatClient;
    private final ToolCallback[] paperTools;
    private final CitationVerifier citationVerifier;

    @Autowired
    public PaperApp(@Qualifier("paperAppProfile") AppProfile profile,
                    ChatModel chatModel,
                    CitationVerifier citationVerifier) {
        this(profile, chatModel, citationVerifier, true);
    }

    /** 供单元测试直接构造，不依赖 Spring 容器。 */
    PaperApp(ChatModel chatModel, PaperDiscoveryTool paperDiscoveryTool) {
        this(AppProfile.defaults("paper", "你是学术论文写作助手。",
                        List.of(paperDiscoveryTool)),
                chatModel, CitationVerifier.noop(), false);
    }

    private PaperApp(AppProfile profile, ChatModel chatModel,
                     CitationVerifier citationVerifier, boolean logAssembly) {
        this.profile = profile;
        AppProfileRuntime.Runtime runtime = AppProfileRuntime.build(chatModel, profile);
        this.chatClient = runtime.chatClient();
        this.paperTools = runtime.toolCallbacks();
        this.citationVerifier = citationVerifier == null ? CitationVerifier.noop() : citationVerifier;
        if (logAssembly) {
            log.info("[paper-app] 应用={} 工具数={} 记忆={}",
                    profile.id(), paperTools.length,
                    profile.chatMemoryRepository().getClass().getSimpleName());
        }
    }

    /** 同步入口：便于调试和验证工具是否真的被调用。 */
    public String doChat(String message, String chatId) {
        return doChat(message, chatId, null);
    }

    public String doChat(String message, String chatId, String module) {
        return chatClient.prompt()
                .system(systemPrompt(module))
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, chatId))
                .toolCallbacks(paperTools)
                .call()
                .content();
    }

    /** SSE 流式入口：供前端使用。 */
    public Flux<String> doChatByStream(String message, String chatId) {
        return doChatByStream(message, chatId, null);
    }

    /**
     * 前端选择的写作模块作为系统提示词注入，而不是拼进 user message：
     * 不会污染会话记忆，也不会让用户每句话都带一段前缀。
     * 模型据此在调用 searchLibrary 时传入对应的 module 参数。
     */
    public Flux<String> doChatByStream(String message, String chatId, String module) {
        StringBuffer answer = new StringBuffer();
        Flux<String> body = chatClient.prompt()
                .system(systemPrompt(module))
                .user(message)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, chatId))
                .toolCallbacks(paperTools)
                .stream()
                .content()
                .doOnNext(answer::append);

        // 引用核验是应用级开关，关掉的应用就是纯流式对话。
        if (!profile.citationAudit()) {
            return body;
        }
        // concatWith 保证核验块只在正文流结束后才发出；defer 让读取发生在订阅时，
        // 此时 answer 已累积完整。核验失败也不能中断已经输出给用户的正文。
        Flux<String> audit = Flux.defer(() -> {
            String json;
            try {
                json = citationVerifier.auditJson(answer.toString());
            } catch (Exception e) {
                log.warn("[paper-app] 引用核验失败: {}", e.toString());
                json = EMPTY_AUDIT;
            }
            return Flux.just(CITATION_AUDIT_PREFIX + json + CITATION_AUDIT_SUFFIX);
        });
        return body.concatWith(audit);
    }

    /** 模块上下文是论文场景特有的，基底提示词来自 AppProfile 配置。 */
    private String systemPrompt(String module) {
        WritingModule target = WritingModule.from(module);
        if (target == WritingModule.GENERAL && (module == null || module.isBlank()
                || "general".equalsIgnoreCase(module))) {
            return profile.systemPrompt();
        }
        return profile.systemPrompt() + "\n\n本次对话用户正在撰写「" + target.description()
                + "」模块（模块代码 " + target.code()
                + "）。调用 searchLibrary 时请传入该模块代码，优先参考该模块相关文献。";
    }
}
