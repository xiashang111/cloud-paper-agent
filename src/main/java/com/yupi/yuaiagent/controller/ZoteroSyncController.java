package com.yupi.yuaiagent.controller;

import com.yupi.yuaiagent.zotero.ZoteroSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Zotero 增量同步的运行状态与手动触发入口。
 *
 * <p>状态只读、公开可访问（不含密钥）；触发同步属于写操作，
 * 与文献导入共用 {@code X-Admin-Token}，未配置 token 时接口直接拒绝。
 */
@RestController
@RequestMapping("/ai/paper_app/library/zotero")
public class ZoteroSyncController {

    private static final Logger log = LoggerFactory.getLogger(ZoteroSyncController.class);

    @Autowired(required = false)
    private ZoteroSyncService zoteroSyncService;

    @Value("${paper.admin-token:}")
    private String adminToken;

    @GetMapping("/status")
    public Map<String, Object> status() {
        if (zoteroSyncService == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", false);
            out.put("configured", false);
            out.put("mode", "zotero-web-api-v3");
            out.put("error", "当前未启用 cloudbase profile，Zotero 同步不可用");
            return out;
        }
        return zoteroSyncService.status();
    }

    @PostMapping("/sync")
    public ResponseEntity<Map<String, Object>> sync(
            @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        if (adminToken == null || adminToken.isBlank()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "服务端未配置 PAPER_ADMIN_TOKEN，同步接口已禁用"));
        }
        if (!adminToken.equals(token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "X-Admin-Token 无效"));
        }
        if (zoteroSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "当前未启用 cloudbase profile，Zotero 同步不可用"));
        }
        try {
            ZoteroSyncService.SyncResult result = zoteroSyncService.sync();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", result.status());
            out.put("fromVersion", result.fromVersion());
            out.put("toVersion", result.toVersion());
            out.put("fetched", result.fetched());
            out.put("upserted", result.upserted());
            out.put("skipped", result.skipped());
            out.put("deletedKeys", result.deletedKeys());
            out.put("message", result.message());
            out.put("checkpointAdvanced", result.checkpointAdvanced());
            out.put("checkpointPersisted", result.checkpointPersisted());
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.warn("[zotero-api] 手动同步异常: {}", e.toString());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "同步失败: " + e.getMessage()));
        }
    }
}
