package com.yupi.yuaiagent.controller;

import com.yupi.yuaiagent.paper.WritingDraftService;
import com.yupi.yuaiagent.paper.WritingPatternService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * 结构化写作草稿接口：把论文助手从「聊天」升级为「可导出的写作产物」。
 *
 * <p>只读检索 + 一次模型调用，不需要管理 token；但公网可调用 LLM 会带来成本，
 * 因此加了一个轻量并发闸门。生产环境应替换为按用户的配额限流。
 */
@RestController
@RequestMapping("/ai/paper_app/writing")
public class WritingDraftController {

    private static final Logger log = LoggerFactory.getLogger(WritingDraftController.class);
    private static final int MAX_TOPIC_CHARS = 300;
    private static final int MAX_INSTRUCTIONS_CHARS = 500;
    private static final Semaphore CONCURRENCY = new Semaphore(3);
    private static final Semaphore PATTERN_CONCURRENCY = new Semaphore(6);

    /** 非 cloudbase profile 下草稿服务不存在，保证应用仍可启动。 */
    @Autowired(required = false)
    private WritingDraftService writingDraftService;

    @Autowired(required = false)
    private WritingPatternService writingPatternService;

    @PostMapping("/draft")
    public ResponseEntity<?> draft(@RequestBody(required = false) Map<String, String> payload) {
        if (writingDraftService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "当前未启用 cloudbase profile，写作草稿不可用"));
        }
        if (payload == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "请求体需为 JSON 对象"));
        }
        String topic = trim(payload.get("topic"));
        if (topic.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "topic 不能为空"));
        }
        if (topic.length() > MAX_TOPIC_CHARS) {
            topic = topic.substring(0, MAX_TOPIC_CHARS);
        }
        String instructions = trim(payload.get("instructions"));
        if (instructions.length() > MAX_INSTRUCTIONS_CHARS) {
            instructions = instructions.substring(0, MAX_INSTRUCTIONS_CHARS);
        }
        String module = trim(payload.get("module"));

        if (!CONCURRENCY.tryAcquire()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "草稿生成请求过多，请稍后重试"));
        }
        try {
            return ResponseEntity.ok(writingDraftService.generate(module, topic, instructions));
        } catch (Exception e) {
            log.warn("[writing-api] 草稿生成异常: {}", e.toString());
            return ResponseEntity.ok(writingDraftService.generate("general", "", ""));
        } finally {
            CONCURRENCY.release();
        }
    }

    /**
     * 表达写法启发：不调用 LLM，只做三级检索（文献级 → 页块级 → 修辞级）。
     *
     * <p>请求体：{@code {"module":"intro","move":"gap","topic":"...","topK":8}}。
     * 返回的 sentence 逐字摘自库内 PDF 原文，带 DOI 与 PDF 物理页码，可直接核对。
     */
    @PostMapping(value = "/patterns", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> patterns(@RequestBody(required = false) Map<String, Object> payload) {
        if (writingPatternService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body("{\"status\":\"UNAVAILABLE\",\"cards\":[],"
                            + "\"note\":\"当前未启用 cloudbase profile，写法层不可用\"}");
        }
        if (payload == null) {
            return ResponseEntity.badRequest().body("{\"status\":\"EMPTY_TOPIC\",\"cards\":[]}");
        }
        String topic = trim(str(payload.get("topic")));
        String module = trim(str(payload.get("module")));
        String move = trim(str(payload.get("move")));
        int topK = intOf(payload.get("topK"), 8);
        if (!PATTERN_CONCURRENCY.tryAcquire()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body("{\"status\":\"BUSY\",\"cards\":[],\"note\":\"写法检索请求过多，请稍后重试\"}");
        }
        try {
            return ResponseEntity.ok(WritingPatternService.toJson(
                    writingPatternService.suggest(module, move, topic, topK)));
        } catch (Exception e) {
            log.warn("[writing-api] 写法检索异常: {}", e.toString());
            return ResponseEntity.ok("{\"status\":\"UNAVAILABLE\",\"cards\":[],"
                    + "\"note\":\"写法检索暂时不可用，请勿编造原文句式\"}");
        } finally {
            PATTERN_CONCURRENCY.release();
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static int intOf(Object o, int fallback) {
        if (o == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
