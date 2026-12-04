package com.yupi.yuaiagent.controller;

import com.yupi.yuaiagent.app.AppProfile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读的「应用清单」接口：把配置驱动这件事变成可以当场指出来的证据。
 *
 * <p>访问 {@code GET /api/ai/app/profiles} 即可看到当前注册了哪些应用、
 * 各自挂了哪些工具、用哪种会话记忆、窗口多大、是否开启引用核验。
 * 不返回系统提示词正文，避免把内部指令暴露到公网。
 */
@RestController
@RequestMapping("/ai/app")
public class AppProfileController {

    private final List<AppProfile> profiles;

    public AppProfileController(List<AppProfile> profiles) {
        this.profiles = profiles;
    }

    @GetMapping("/profiles")
    public Map<String, Object> profiles() {
        List<Map<String, Object>> items = profiles.stream().map(this::describe).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("profiles", items);
        out.put("note", "每个应用由一份 AppProfile 声明；新增应用只需再注册一个 Bean 并复用 AppProfileRuntime.build");
        return out;
    }

    private Map<String, Object> describe(AppProfile profile) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", profile.id());
        item.put("displayName", profile.displayName());
        item.put("promptChars", profile.systemPrompt().length());
        item.put("toolCount", profile.tools().size());
        item.put("toolClasses", profile.tools().stream()
                .map(tool -> tool.getClass().getSimpleName()).toList());
        item.put("memoryType", profile.chatMemoryRepository().getClass().getSimpleName());
        item.put("maxMessages", profile.maxMessages());
        item.put("citationAudit", profile.citationAudit());
        return item;
    }
}
