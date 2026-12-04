package com.yupi.yuaiagent.paper;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 论文写作模块。
 *
 * <p>模块标签是「按写作模块检索文献」的第一道过滤，比全库向量检索相关性更高。
 * 迁移 Zotero 时按分类名 / 标签 / 标题 / 摘要中的关键词自动推断，允许一篇文献
 * 同时归属多个模块；推断不出时归为 {@link #GENERAL}，保证不会漏检。
 */
public enum WritingModule {

    INTRO("intro", "引言 / 研究背景 / 问题动机"),
    RELATED_WORK("related_work", "相关工作 / 综述 / 研究现状"),
    METHOD("method", "方法 / 模型 / 算法 / 框架"),
    EXPERIMENT("experiment", "实验 / 评估 / 数据集 / 指标"),
    DISCUSSION("discussion", "讨论 / 局限 / 未来工作"),
    GENERAL("general", "通用，任意模块检索均可命中");

    private final String code;
    private final String description;

    WritingModule(String code, String description) {
        this.code = code;
        this.description = description;
    }

    public String code() {
        return code;
    }

    public String description() {
        return description;
    }

    /** 从 code 解析，未知值统一返回 GENERAL，避免工具传入非法模块导致空结果。 */
    public static WritingModule from(String raw) {
        if (raw == null) {
            return GENERAL;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        for (WritingModule module : values()) {
            if (module.code.equals(value) || module.name().toLowerCase(Locale.ROOT).equals(value)) {
                return module;
            }
        }
        return GENERAL;
    }

    /**
     * 关键词推断。规则刻意保守：宁可多打标签（GENERAL 兜底），也不要因为规则太严
     * 导致某篇文献在任何模块下都检索不到。
     *
     * @param texts Zotero 分类名、标签、标题、摘要等文本片段
     */
    public static Set<String> infer(String... texts) {
        Set<String> modules = new LinkedHashSet<>();
        String blob = String.join(" ", texts).toLowerCase(Locale.ROOT);
        if (blob.isBlank()) {
            modules.add(GENERAL.code);
            return modules;
        }

        if (containsAny(blob, "综述", "review", "survey", "overview", "研究现状",
                "state of the art", "systematic", "bibliometric")) {
            modules.add(RELATED_WORK.code);
            modules.add(INTRO.code);
        }
        if (containsAny(blob, "评估", "评测", "benchmark", "evaluation", "evaluate",
                "dataset", "数据集", "metric", "指标", "empirical", "ablation", "消融",
                "comparison", "对比")) {
            modules.add(EXPERIMENT.code);
        }
        // 只用「方法特有」的信号，不用 model / method / training 这类几乎每篇
        // ML 摘要都出现的泛词（实测会让 65/68 篇全被标成 method，过滤形同虚设）。
        if (containsAny(blob, "we propose", "we introduce", "our method", "our framework",
                "novel architecture", "proposed model", "fine-tun", "微调",
                "lora", "low-rank adaptation", "parameter-efficient",
                "prompt tuning", "pretrain", "预训练", "from zero train",
                "loss function", "training objective", "算法设计")) {
            modules.add(METHOD.code);
        }
        if (containsAny(blob, "discussion", "讨论", "limitation", "局限", "future work",
                "future direction", "未来", "challenge", "挑战", "perspective", "展望",
                "ethical", "伦理")) {
            modules.add(DISCUSSION.code);
        }
        if (containsAny(blob, "background", "背景", "motivation", "动机", "introduction",
                "引言", "problem", "问题")) {
            modules.add(INTRO.code);
        }

        if (modules.isEmpty()) {
            modules.add(GENERAL.code);
        }
        // GENERAL 作为兜底标签始终加入：模块检索时也会带上它，避免规则漏判
        modules.add(GENERAL.code);
        return modules;
    }

    private static boolean containsAny(String blob, String... keywords) {
        for (String keyword : keywords) {
            if (blob.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
