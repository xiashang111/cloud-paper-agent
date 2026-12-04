package com.yupi.yuaiagent.rag;

import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.List;

/**
 * cloudbase profile 下的知识库配置。
 *
 * <p>提供与教程同名的 {@code loveAppVectorStore} Bean，因此 LoveApp 里的
 * {@code QuestionAnswerAdvisor} 无需任何改动即可切换到 CloudBase HTTP 向量库。
 * 灌库只在表为空时执行一次；灌库失败只记日志、不阻断应用启动。
 * 这里故意不使用 MyKeywordEnricher（它会为每个文档片段再调一次大模型，
 * 教学文档拆出的片段较多，会显著拖慢启动并消耗额外 token）。
 */
@Configuration
@Profile("cloudbase")
public class CloudBaseHttpVectorStoreConfig {

    private static final Logger log = LoggerFactory.getLogger(CloudBaseHttpVectorStoreConfig.class);

    @Value("${cloudbase.rdb.base-url}")
    private String rdbBaseUrl;

    @Value("${cloudbase.rdb.api-key}")
    private String apiKey;

    @Value("${cloudbase.rdb.seed-on-startup:true}")
    private boolean seedOnStartup;

    @Resource
    private LoveAppDocumentLoader loveAppDocumentLoader;

    @Bean
    VectorStore loveAppVectorStore(EmbeddingModel dashscopeEmbeddingModel) {
        CloudBaseHttpVectorStore store = new CloudBaseHttpVectorStore(dashscopeEmbeddingModel, rdbBaseUrl, apiKey);
        if (!seedOnStartup) {
            log.info("已跳过知识库灌库（cloudbase.rdb.seed-on-startup=false）");
            return store;
        }
        try {
            long existing = store.count();
            if (existing > 0) {
                log.info("CloudBase 向量库已有 {} 条记录，跳过灌库", existing);
                return store;
            }
            List<Document> documents = loveAppDocumentLoader.loadMarkdowns();
            if (documents.isEmpty()) {
                log.warn("未找到 classpath:document/*.md，知识库为空");
                return store;
            }
            store.add(documents);
            log.info("CloudBase 知识库初始化完成，共写入 {} 个文档片段", documents.size());
        } catch (Exception e) {
            log.error("CloudBase 知识库初始化失败（不阻断启动，可修复后重启重试）", e);
        }
        return store;
    }
}
