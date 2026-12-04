package com.yupi.yuaiagent.zotero;

import com.fasterxml.jackson.databind.JsonNode;
import com.yupi.yuaiagent.paper.PaperLibraryService;
import com.yupi.yuaiagent.paper.PaperRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zotero 在线文献库 → 云端文献库的增量同步。
 *
 * <p>一次配置免维护：配好只读 API Key 与 userID 后，容器存活期间按固定间隔自动拉增量；
 * 也可由外部定时器调用带鉴权的 HTTP 接口触发（CloudRun 缩容到 0 时定时线程会停，
 * 这是 Serverless 的固有限制，见 README/部署说明）。
 *
 * <p>正确性契约：
 * <ol>
 *     <li>只有整轮成功（含所有批次 upsert）才推进 {@code since} 版本检查点；</li>
 *     <li>失败/限流/超时都不推进，下一轮用同一个 since 重放，靠 DOI 幂等保证不重复；</li>
 *     <li>已存在文献也会更新摘要向量，元数据变更不会烂在库里；</li>
 *     <li>删除只上报 key，不物理删除云端数据（三份关联数据误删代价过高）。</li>
 * </ol>
 */
public class ZoteroSyncService {

    private static final Logger log = LoggerFactory.getLogger(ZoteroSyncService.class);

    private final ZoteroApiClient api;
    private final PaperLibraryService library;
    private final ZoteroSyncStateStore state;
    private final int pageSize;
    private final int maxPages;
    private final boolean enabled;
    private final long intervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile SyncResult lastResult;

    public ZoteroSyncService(ZoteroApiClient api, PaperLibraryService library,
                             ZoteroSyncStateStore state, int pageSize, int maxPages,
                             boolean enabled, long intervalMs) {
        this.api = api;
        this.library = library;
        this.state = state;
        this.pageSize = Math.max(1, Math.min(pageSize, 100));
        this.maxPages = Math.max(1, Math.min(maxPages, 200));
        this.enabled = enabled;
        this.intervalMs = intervalMs;
        this.lastResult = new SyncResult("NEVER", 0, 0, 0, 0, 0,
                List.of(), "尚未执行同步", false, state.persisted());
    }

    public record SyncResult(String status, long fromVersion, long toVersion,
                             int fetched, int upserted, int skipped,
                             List<String> deletedKeys, String message,
                             boolean checkpointAdvanced, boolean checkpointPersisted) {
    }

    /**
     * 定时入口。配置缺失时直接返回，不产生错误日志、不影响容器启动。
     * fixedDelay 而不是 fixedRate：上一轮没跑完不会叠加下一轮。
     */
    @Scheduled(fixedDelayString = "${zotero.sync.interval-ms:21600000}",
            initialDelayString = "${zotero.sync.initial-delay-ms:120000}")
    public void scheduledSync() {
        if (!enabled) {
            return;
        }
        SyncResult result = sync();
        log.info("[zotero-sync] 定时同步 status={} fetched={} upserted={} version={}->{}",
                result.status(), result.fetched(), result.upserted(),
                result.fromVersion(), result.toVersion());
    }

    public SyncResult sync() {
        if (!enabled) {
            return result("DISABLED", 0, 0, 0, 0, 0, List.of(),
                    "Zotero 同步未启用（zotero.sync.enabled=false）", false);
        }
        if (!api.configured()) {
            return result("NOT_CONFIGURED", 0, 0, 0, 0, 0, List.of(),
                    "未配置 ZOTERO_USER_ID / ZOTERO_API_KEY，跳过同步", false);
        }
        if (!running.compareAndSet(false, true)) {
            return result("BUSY", state.snapshotVersion(), state.snapshotVersion(), 0, 0, 0,
                    List.of(), "已有同步任务在执行，本次跳过", false);
        }
        long since = 0;
        try {
            since = state.load();
            long maxVersion = since;
            List<PaperRecord> all = new ArrayList<>();
            for (int page = 0; page < maxPages; page++) {
                ZoteroApiClient.Page batch = api.fetchItems(since, page * pageSize, pageSize);
                JsonNode items = batch.items();
                all.addAll(ZoteroItemMapper.mapItems(items));
                maxVersion = Math.max(maxVersion, batch.libraryVersion());
                // 响应头缺失时，用本页条目的最大 version 兜底，避免检查点永远不推进
                if (items != null && items.isArray()) {
                    for (JsonNode item : items) {
                        long v = item.path("version").asLong(0);
                        if (v > maxVersion) {
                            maxVersion = v;
                        }
                    }
                }
                if (items == null || !items.isArray() || items.size() < pageSize) {
                    break;
                }
            }

            List<String> deletedKeys = List.of();
            try {
                deletedKeys = ZoteroItemMapper.extractDeletedKeys(api.fetchDeleted(since));
            } catch (Exception e) {
                log.warn("[zotero-sync] 删除清单读取失败（不影响新增/更新）: {}", e.toString());
            }

            if (all.isEmpty()) {
                state.save(maxVersion, "no-change");
                return result("NO_CHANGE", since, maxVersion, 0, 0, 0, deletedKeys,
                        "本轮无文献变更" + (deletedKeys.isEmpty() ? ""
                                : "；检测到 " + deletedKeys.size() + " 个 Zotero 删除条目（仅上报，不删云端数据）"),
                        maxVersion > since);
            }

            PaperLibraryService.UpsertResult upsert =
                    library.upsertForSync(all, "zotero-api");
            if (!upsert.errors().isEmpty()) {
                return result("FAILED", since, since, all.size(), upsert.upserted(),
                        upsert.skipped(), deletedKeys,
                        "部分批次写入失败，检查点未推进，下轮自动重放：" + upsert.errors().get(0),
                        false);
            }
            state.save(maxVersion, "ok:" + upsert.upserted());
            String message = "同步完成：新增/更新 " + upsert.upserted() + " 篇"
                    + (deletedKeys.isEmpty() ? ""
                    : "；Zotero 删除 " + deletedKeys.size() + " 条（仅上报，未删云端数据）");
            return result("OK", since, maxVersion, all.size(), upsert.upserted(),
                    upsert.skipped(), deletedKeys, message, maxVersion > since);
        } catch (Exception e) {
            log.warn("[zotero-sync] 同步失败，检查点未推进: {}", e.toString());
            return result("FAILED", since, since, 0, 0, 0, List.of(),
                    "同步失败：" + e.getMessage() + "；检查点未推进，下轮自动重放", false);
        } finally {
            running.set(false);
        }
    }

    public Map<String, Object> status() {
        // 主动探测一次检查点表：没执行 DDL 时 load() 会把 persisted 置 false，
        // 状态页才不会误报「已持久化」。只读调用，低频运维接口无副作用。
        state.load();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("configured", api.configured());
        out.put("mode", "zotero-web-api-v3");
        out.put("intervalMs", intervalMs);
        out.put("running", running.get());
        out.putAll(state.snapshot());
        out.put("lastSync", lastResult);
        return out;
    }

    public SyncResult lastResult() {
        return lastResult;
    }

    private SyncResult result(String status, long from, long to, int fetched,
                              int upserted, int skipped, List<String> deletedKeys,
                              String message, boolean advanced) {
        SyncResult r = new SyncResult(status, from, to, fetched, upserted, skipped,
                deletedKeys, message, advanced, state.persisted());
        lastResult = r;
        return r;
    }
}
