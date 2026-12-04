package com.yupi.yuaiagent.zotero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Zotero 增量检查点：{@code since=<libraryVersion>} 的版本号必须持久化，
 * 否则每次重启都要全量拉一遍。
 *
 * <p>检查点表是可选增强：如果还没执行 DDL（或权限未授权），自动降级为进程内存版本，
 * 行为仍然正确 —— 只是重启后会重拉全量，靠 DOI 幂等 upsert 保证不产生重复数据。
 * 这样「配置一次 Key 就能跑」不会因为少建一张表而启动失败。
 *
 * <p>只有整轮同步成功才调用 {@link #save}，失败时版本不推进，下一轮自然重放。
 */
public class ZoteroSyncStateStore {

    private static final Logger log = LoggerFactory.getLogger(ZoteroSyncStateStore.class);
    private static final String STATE_ID = "zotero";

    private static final String LOAD_SQL = """
            SELECT library_version, last_sync_at, last_result
            FROM public.zotero_sync_state WHERE id = $1::text LIMIT 1
            """;

    private final CloudBaseRdbClient rdb;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile boolean persisted = true;
    private volatile long memoryVersion = 0;
    private volatile String lastSyncAt = "";
    private volatile String lastResult = "never";

    public ZoteroSyncStateStore(CloudBaseRdbClient rdb) {
        this.rdb = rdb;
    }

    public long load() {
        if (rdb == null) {
            return memoryVersion;
        }
        // 每次都重新探测，不能因为早期降级就把 persisted 永久短路：
        // 检查点表的 DDL 常常是在服务已经启动、甚至已经失败探测过之后才执行的，
        // 若这里直接 return，建表后不重启就永远用不回持久化检查点。
        try {
            JsonNode rows = rdb.sql(LOAD_SQL, List.of(STATE_ID));
            persisted = rows != null && rows.isArray();
            if (persisted && !rows.isEmpty()) {
                long version = rows.get(0).path("library_version").asLong(0);
                memoryVersion = version;
                lastSyncAt = rows.get(0).path("last_sync_at").asText("");
                lastResult = rows.get(0).path("last_result").asText("");
                return version;
            }
            return memoryVersion;
        } catch (Exception e) {
            // 表不存在 / 角色无权限：降级内存，不阻断同步；下次 load 仍会重试探测
            persisted = false;
            log.warn("[zotero-state] 检查点表不可读，降级为内存版本: {}", e.toString());
            return memoryVersion;
        }
    }

    public void save(long version, String result) {
        memoryVersion = version;
        lastSyncAt = Instant.now().toString();
        lastResult = result;
        if (!persisted || rdb == null) {
            return;
        }
        try {
            ObjectNode row = mapper.createObjectNode();
            row.put("id", STATE_ID);
            row.put("library_version", version);
            row.put("last_sync_at", lastSyncAt);
            row.put("last_result", result);
            ArrayNode body = mapper.createArrayNode().add(row);
            rdb.rest("zotero_sync_state", "POST", "on_conflict=id", body.toString(),
                    Map.of("Prefer", "resolution=merge-duplicates, return=minimal"));
        } catch (Exception e) {
            persisted = false;
            log.warn("[zotero-state] 检查点写入失败，降级为内存版本: {}", e.toString());
        }
    }

    public boolean persisted() {
        return persisted;
    }

    public long snapshotVersion() {
        return memoryVersion;
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("libraryVersion", memoryVersion);
        out.put("lastSyncAt", lastSyncAt);
        out.put("lastResult", lastResult);
        out.put("checkpointPersisted", persisted);
        return out;
    }
}
