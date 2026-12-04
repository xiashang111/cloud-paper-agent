package com.yupi.yuaiagent.config;

import com.yupi.yuaiagent.paper.CitationVerifier;
import com.yupi.yuaiagent.paper.PaperLibraryService;
import com.yupi.yuaiagent.paper.PaperPageService;
import com.yupi.yuaiagent.paper.WritingDraftService;
import com.yupi.yuaiagent.paper.WritingPatternService;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import com.yupi.yuaiagent.rag.PgChatMemoryRepository;
import com.yupi.yuaiagent.tools.PaperLibraryTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * 论文助手的云端组件装配。
 *
 * <p>cloudbase profile 下启用云端 PG 通道（文献库 + 持久化会话记忆）；
 * 其他 profile 下退化为内存记忆、不注册文献库工具，保证本地开发仍能启动，
 * 不会因为缺少 CloudBase 配置而报 Bean 缺失。
 */
@Configuration
public class PaperCloudConfig {

    private static final Logger log = LoggerFactory.getLogger(PaperCloudConfig.class);

    // ===== cloudbase profile：云端 PG 通道 =====

    @Bean
    @Profile("cloudbase")
    public CloudBaseRdbClient cloudBaseRdbClient(
            @Value("${cloudbase.rdb.base-url}") String baseUrl,
            @Value("${cloudbase.rdb.api-key}") String apiKey) {
        log.info("[paper-cloud] 已启用 CloudBase PG HTTP 通道");
        return new CloudBaseRdbClient(baseUrl, apiKey);
    }

    @Bean
    @Profile("cloudbase")
    public PaperLibraryService paperLibraryService(
            CloudBaseRdbClient rdb,
            EmbeddingModel embeddingModel,
            @Value("${paper.library.similarity-threshold:0.10}") double similarityThreshold) {
        log.info("[paper-cloud] 文献库相似度阈值={}", similarityThreshold);
        return new PaperLibraryService(rdb, embeddingModel, similarityThreshold);
    }

    @Bean
    @Profile("cloudbase")
    public PaperPageService paperPageService(
            CloudBaseRdbClient rdb,
            EmbeddingModel embeddingModel,
            @Value("${paper.library.page-similarity-threshold:0.10}") double similarityThreshold) {
        log.info("[paper-cloud] 页级全文索引相似度阈值={}", similarityThreshold);
        return new PaperPageService(rdb, embeddingModel, similarityThreshold);
    }

    @Bean
    @Profile("cloudbase")
    public WritingPatternService writingPatternService(PaperLibraryService library,
                                                       PaperPageService pageService) {
        return new WritingPatternService(library, pageService);
    }

    @Bean
    @Profile("cloudbase")
    public PaperLibraryTool paperLibraryTool(PaperLibraryService library,
                                             PaperPageService pageService,
                                             WritingPatternService patternService) {
        return new PaperLibraryTool(library, pageService, patternService);
    }

    /**
     * 引用溯源校验器：所有 profile 都注册，非 cloudbase 下拿不到 RDB 通道则自动降级，
     * 保证 PaperApp 在本地 / 单元测试里也能正常构造。
     */
    @Bean
    public CitationVerifier citationVerifier(ObjectProvider<CloudBaseRdbClient> rdbProvider) {
        return new CitationVerifier(rdbProvider.getIfAvailable());
    }

    @Bean
    @Profile("cloudbase")
    public WritingDraftService writingDraftService(PaperLibraryService library,
                                                   PaperPageService pageService,
                                                   CitationVerifier verifier,
                                                   ChatModel chatModel) {
        return new WritingDraftService(library, pageService, verifier, chatModel);
    }

    // ===== 所有 profile：会话记忆 =====
    // 云端持久化，本地内存。PaperApp 通过 @Qualifier 注入这个 Bean。

    @Bean
    public ChatMemoryRepository paperChatMemoryRepository(
            ObjectProvider<CloudBaseRdbClient> rdbProvider,
            @Value("${app.paper.id:paper}") String appId) {
        CloudBaseRdbClient rdb = rdbProvider.getIfAvailable();
        if (rdb == null) {
            log.info("[paper-cloud] 非 cloudbase profile，会话记忆使用内存实现");
            return new InMemoryChatMemoryRepository();
        }
        log.info("[paper-cloud] 会话记忆使用 CloudBase PG 持久化，app={}", appId);
        return new PgChatMemoryRepository(rdb, appId);
    }
}
