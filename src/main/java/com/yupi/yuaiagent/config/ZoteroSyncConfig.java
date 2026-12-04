package com.yupi.yuaiagent.config;

import com.yupi.yuaiagent.paper.PaperLibraryService;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import com.yupi.yuaiagent.zotero.ZoteroApiClient;
import com.yupi.yuaiagent.zotero.ZoteroSyncService;
import com.yupi.yuaiagent.zotero.ZoteroSyncStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Zotero Web API v3 增量同步的装配。
 *
 * <p>只在 cloudbase profile 下启用：非云端 profile 没有 CloudBaseRdbClient，
 * 不应该为了一个可选能力让本地启动失败。
 *
 * <p>默认 enabled=true，但没配 ZOTERO_USER_ID / ZOTERO_API_KEY 时同步任务会直接跳过，
 * 因此「填两把只读凭证即生效」，不需要再改一处开关。
 */
@Configuration
@EnableScheduling
@Profile("cloudbase")
public class ZoteroSyncConfig {

    private static final Logger log = LoggerFactory.getLogger(ZoteroSyncConfig.class);

    @Bean
    public ZoteroSyncService zoteroSyncService(
            PaperLibraryService library,
            CloudBaseRdbClient rdb,
            @Value("${zotero.sync.enabled:true}") boolean enabled,
            @Value("${zotero.sync.user-id:}") String userId,
            @Value("${zotero.sync.api-key:}") String apiKey,
            @Value("${zotero.sync.base-url:https://api.zotero.org}") String baseUrl,
            @Value("${zotero.sync.timeout-seconds:8}") int timeoutSeconds,
            @Value("${zotero.sync.page-size:100}") int pageSize,
            @Value("${zotero.sync.max-pages:50}") int maxPages,
            @Value("${zotero.sync.interval-ms:21600000}") long intervalMs) {

        ZoteroApiClient api = new ZoteroApiClient(baseUrl, userId, apiKey, timeoutSeconds);
        ZoteroSyncStateStore state = new ZoteroSyncStateStore(rdb);
        log.info("[zotero-sync] 已装配 Web API v3 增量同步 enabled={} configured={} intervalMs={}",
                enabled, api.configured(), intervalMs);
        return new ZoteroSyncService(api, library, state, pageSize, maxPages, enabled, intervalMs);
    }
}
