package com.yupi.yuaiagent.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yupi.yuaiagent.paper.PaperLibraryService;
import com.yupi.yuaiagent.paper.PaperPageRecord;
import com.yupi.yuaiagent.paper.PaperPageService;
import com.yupi.yuaiagent.paper.PaperRecord;
import com.yupi.yuaiagent.paper.WritingModule;
import com.yupi.yuaiagent.paper.WritingMove;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 云端文献库管理接口。
 *
 * <p>「完全云端」意味着灌库不能依赖本地脚本连数据库，必须提供 HTTP 入口。
 * 但公网暴露写接口是新增的攻击面，因此强制 token 鉴权：
 * 未配置 {@code PAPER_ADMIN_TOKEN} 时<b>拒绝所有写操作</b>（安全默认，不会因忘记配置而裸奔）。
 */
@RestController
@RequestMapping("/ai/paper_app/library")
public class PaperLibraryController {

    private static final Logger log = LoggerFactory.getLogger(PaperLibraryController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 非 cloudbase profile 下文献库 Bean 不存在，用 required=false 保证应用仍可启动。 */
    @Autowired(required = false)
    private PaperLibraryService paperLibraryService;

    @Autowired(required = false)
    private PaperPageService paperPageService;

    @Value("${paper.admin-token:}")
    private String adminToken;

    /**
     * 导入文献。请求体示例：
     * <pre>
     * {"source":"zotero","papers":[{"doi":"10.x","title":"...","abstractText":"..."}]}
     * </pre>
     * 以 DOI 幂等去重，重复提交同一批是安全的（便于失败重放）。
     */
    @PostMapping("/import")
    public ResponseEntity<Map<String, Object>> importPapers(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestBody String body) {
        Map<String, Object> denied = checkAdmin(token);
        if (denied != null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(denied);
        }
        if (paperLibraryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                    Map.of("error", "当前未启用 cloudbase profile，云端文献库不可用"));
        }
        try {
            JsonNode root = MAPPER.readTree(body == null ? "" : body);
            JsonNode array = root.isArray() ? root : root.path("papers");
            if (!array.isArray() || array.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("error", "请求体需包含非空 papers 数组"));
            }
            List<PaperRecord> records = new ArrayList<>();
            for (JsonNode node : array) {
                records.add(MAPPER.treeToValue(node, PaperRecord.class));
            }
            String source = root.path("source").asText("api");
            PaperLibraryService.ImportResult result = paperLibraryService.importPapers(records, source);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", result.total());
            out.put("inserted", result.inserted());
            out.put("skipped", result.skipped());
            out.put("batchId", result.batchId());
            out.put("errors", result.errors());
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.warn("[paper-library-api] 导入请求解析失败: {}", e.toString());
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败: " + e.getMessage()));
        }
    }

    /**
     * 导入 PDF 全文页块（离线 ETL 产物的分批 HTTP 入口）。
     *
     * <p>请求体：{@code {"source":"zotero-pdf","pages":[{"doi","title","page","chunkIndex","text"}]}}。
     * 幂等键为 lower(doi)+page+chunkIndex，重复提交同一批是安全的，便于失败重放。
     * 单次上限 100 条，脚本按 50 条分批调用以控制请求体大小与服务端耗时。
     */
    @PostMapping("/pages/import")
    public ResponseEntity<Map<String, Object>> importPages(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestBody String body) {
        Map<String, Object> denied = checkAdmin(token);
        if (denied != null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(denied);
        }
        if (paperPageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                    Map.of("error", "当前未启用 cloudbase profile，页级全文索引不可用"));
        }
        try {
            JsonNode root = MAPPER.readTree(body == null ? "" : body);
            JsonNode array = root.isArray() ? root : root.path("pages");
            if (!array.isArray() || array.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("error", "请求体需包含非空 pages 数组"));
            }
            List<PaperPageRecord> records = new ArrayList<>();
            for (JsonNode node : array) {
                records.add(MAPPER.treeToValue(node, PaperPageRecord.class));
            }
            String source = root.path("source").asText("zotero-pdf");
            PaperPageService.ImportResult result = paperPageService.importPages(records, source);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", result.total());
            out.put("inserted", result.inserted());
            out.put("skipped", result.skipped());
            out.put("batchId", result.batchId());
            out.put("errors", result.errors());
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.warn("[paper-library-api] 页块导入请求解析失败: {}", e.toString());
            return ResponseEntity.badRequest().body(Map.of("error", "请求体解析失败: " + e.getMessage()));
        }
    }

    /** 只读查看某篇文献的 PDF 页片段，便于核对页码与原文；无需鉴权。 */
    @GetMapping("/pages")
    public Map<String, Object> pages(
            @RequestParam(value = "doi", required = false, defaultValue = "") String doi,
            @RequestParam(value = "page", required = false, defaultValue = "0") int page,
            @RequestParam(value = "limit", required = false, defaultValue = "3") int limit) {
        if (paperPageService == null) {
            return Map.of("count", 0, "evidence", List.of(),
                    "error", "当前未启用 cloudbase profile");
        }
        List<PaperPageService.Evidence> evidences =
                paperPageService.readPages(doi, Math.max(0, page), Math.max(1, Math.min(limit, 10)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", evidences.size());
        out.put("evidence", evidences);
        return out;
    }

    /** 列出写作模块枚举，供前端下拉框使用；无需鉴权。 */
    @GetMapping("/modules")
    public Map<String, Object> modules() {
        Map<String, String> items = new LinkedHashMap<>();
        Arrays.stream(WritingModule.values()).forEach(m -> items.put(m.code(), m.description()));
        return Map.of("modules", items);
    }

    /** 列出修辞功能枚举（写法层第三级），供前端下拉框使用；无需鉴权。 */
    @GetMapping("/moves")
    public Map<String, Object> moves() {
        Map<String, Object> items = new LinkedHashMap<>();
        for (WritingMove move : WritingMove.all()) {
            items.put(move.code(), Map.of(
                    "label", move.label(),
                    "hint", move.hint()));
        }
        return Map.of("moves", items);
    }

    /**
     * 一次性回填存量页块的 moves 标签（只改 metadata，不重算 embedding）。
     *
     * <p>可反复调用直到 remaining=0；失败批次可安全重放。写操作需要 X-Admin-Token，
     * 不暴露给 Agent 工具。
     */
    @PostMapping("/pages/backfill-moves")
    public ResponseEntity<Map<String, Object>> backfillMoves(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit) {
        Map<String, Object> denied = checkAdmin(token);
        if (denied != null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(denied);
        }
        if (paperPageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                    Map.of("error", "当前未启用 cloudbase profile，页级全文索引不可用"));
        }
        try {
            PaperPageService.BackfillResult result = paperPageService.backfillMoves(limit);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("scanned", result.scanned());
            out.put("updated", result.updated());
            out.put("remaining", result.remaining());
            out.put("strategy", result.strategy());
            out.put("errors", result.errors());
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.warn("[paper-library-api] move 回填异常: {}", e.toString());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "回填失败: " + e.getMessage()));
        }
    }

    /** 文献库概览（数量 + 模块分布），只读，供前端展示；无需鉴权。 */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        if (paperLibraryService == null) {
            return Map.of("papers", 0, "vectors", 0, "modules", Map.of(),
                    "fullText", Map.of("chunks", 0, "papers", 0, "pages", 0),
                    "error", "当前未启用 cloudbase profile");
        }
        Map<String, Object> out = new LinkedHashMap<>(paperLibraryService.stats());
        out.put("fullText", paperPageService == null
                ? Map.of("chunks", 0, "papers", 0, "pages", 0)
                : paperPageService.stats());
        return out;
    }

    private Map<String, Object> checkAdmin(String token) {
        if (adminToken == null || adminToken.isBlank()) {
            log.warn("[paper-library-api] 未配置 PAPER_ADMIN_TOKEN，拒绝写操作");
            return Map.of("error", "服务端未配置 PAPER_ADMIN_TOKEN，导入接口已禁用");
        }
        if (!adminToken.equals(token)) {
            return Map.of("error", "X-Admin-Token 无效");
        }
        return null;
    }
}
