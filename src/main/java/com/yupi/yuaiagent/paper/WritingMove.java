package com.yupi.yuaiagent.paper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 修辞功能（rhetorical move）：一段学术文字在论证中「做什么」，而不是「讲什么」。
 *
 * <p>与 {@link WritingModule} 的分工：
 * <ul>
 *     <li>{@code module} 是论文结构位置（引言 / 方法 / 实验…），由文献元数据推断，用于收窄文献集合；</li>
 *     <li>{@code move} 是句段的表达动作（指出空白 / 陈述贡献 / 谨慎限定…），
 *         由 PDF 原文片段的信号短语推断，用于启发「这句话该怎么写」。</li>
 * </ul>
 *
 * <p>刻意用可解释的规则而不是让模型打标：标签要能回填 3413 个存量页块、
 * 要能在 SQL 里下推过滤、要在简历里讲得清「规则可审计、结果可复现」。
 * 一个页块可以同时承担多个修辞动作，因此标签是多值数组；推断不出时只留 general。
 *
 * <p>信号短语全部是学术写作中相对特异的搭配，避免用 model / method / may
 * 这类几乎每段都出现的泛词（模块推断曾因规则过宽导致 65/68 篇全被标成 method）。
 */
public enum WritingMove {

    GAP("gap", "指出研究空白 / 未解决问题",
            "先陈述领域共识，再用转折信号点出尚未解决的问题，最后说明该空白带来的后果；"
                    + "不要直接宣称「首次」，除非原文有明确依据。",
            // 不用裸 "however"：实测会把「However, we fixed the batch size...」
            // 这类方法描述句也标成研究空白，句式卡片随即失去指导意义。
            "however, little", "however, few", "however, there is", "however, most",
            "however, existing", "however, prior", "however, remains",
            "remains unclear", "remains a challenge", "remains an open",
            "little is known", "few studies", "has not been", "have not been",
            "lack of", "lacks ", "limited by", "open question", "yet to be",
            "no prior work", "under-explored", "understudied", "has yet to",
            "尚未", "缺乏", "仍待"),

    CONTRIBUTION("contribution", "陈述本文贡献 / 研究主张",
            "用 In this work / We propose 明确主语，把贡献拆成 2–3 条可验证的陈述；"
                    + "每条贡献后面跟一句可检验的证据或实验安排。",
            "we propose", "we introduce", "we present", "in this paper", "in this work",
            "our contribution", "to the best of our knowledge", "we develop",
            "we design", "this paper presents", "this work presents", "we make",
            "本文提出", "我们提出", "本文主要贡献"),

    METHOD("method", "描述方法 / 模型 / 实验设置",
            "按「输入 → 结构 → 目标函数 → 训练/推理流程」的顺序写，"
                    + "用 we employ / is defined as 引出定义，避免先给结论再补方法。",
            "we train", "we use", "we employ", "we adopt", "consists of",
            "is defined as", "is formulated as", "objective function", "loss function",
            "we compute", "we fine-tune", "we optimize", "we construct",
            "is parameterized", "training procedure", "我们采用", "定义如下"),

    COMPARISON("comparison", "与基线 / 已有工作对比",
            "先统一比较条件（数据集、指标、设置），再写差异幅度，"
                    + "最后给一句条件性解释；不要在条件不一致时直接下「优于」结论。",
            "compared with", "compared to", "compared against", "outperforms",
            "outperformed", "baseline", "in contrast", "whereas", "relative to",
            "state-of-the-art", "surpasses", "yields better", "as opposed to",
            "相比之下", "优于", "与……相比"),

    RESULT("result", "报告结果 / 观察到的现象",
            "先说指标与数值，再说比较对象，最后才解释原因；"
                    + "结果句与解释句分开写，解释部分用 hedging 措辞。",
            "results show", "results demonstrate", "we observe", "we observed",
            "we find that", "we found that", "achieves", "achieved", "improves",
            "improvement of", "accuracy of", "significantly", "yielded",
            "实验表明", "结果表明", "我们观察到"),

    LIMITATION("limitation", "说明局限 / 边界 / 未来工作",
            "把局限写成「在什么条件下不成立」而不是笼统的「仍有不足」；"
                    + "紧接一句未来工作，形成可操作的收束。",
            "limitation", "future work", "may not generalize", "does not generalize",
            "caveat", "we acknowledge", "constrained by", "only consider",
            "remains to be", "is beyond the scope", "we leave", "threats to validity",
            "局限", "不足", "未来工作"),

    HEDGING("hedging", "谨慎限定 / 弱化断言",
            "对解释性、推测性论断使用 may / suggests that / likely，"
                    + "把可验证的事实与作者的推断分开；事实句不要滥用弱化词。",
            "may be", "might be", "could be", "suggests that", "suggest that",
            "we speculate", "appears to", "is likely", "likely due", "to some extent",
            "we hypothesize", "tend to", "potential explanation", "we conjecture",
            "可能", "似乎", "在一定程度上"),

    GENERAL("general", "不限定修辞功能", "不限定修辞动作，按主题相关性返回全部页块。");

    /**
     * 规则版本：写入页块 metadata.moves_version。规则迭代后改这个号，
     * 回填接口会自动只重算版本不一致的页块，无需手工清库、可安全重放。
     */
    public static final String RULES_VERSION = "2";

    private final String code;
    private final String label;
    private final String hint;
    private final List<String> signals;

    WritingMove(String code, String label, String hint, String... signals) {
        this.code = code;
        this.label = label;
        this.hint = hint;
        this.signals = List.of(signals);
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public String hint() {
        return hint;
    }

    public List<String> signals() {
        return signals;
    }

    public boolean isSpecific() {
        return this != GENERAL;
    }

    /** 未知值统一降级为 general，避免工具传参错误导致空结果。 */
    public static WritingMove from(String raw) {
        if (raw == null) {
            return GENERAL;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        for (WritingMove move : values()) {
            if (move.code.equals(value) || move.name().toLowerCase(Locale.ROOT).equals(value)) {
                return move;
            }
        }
        return GENERAL;
    }

    /**
     * 从一段 PDF 原文推断修辞功能标签。始终包含 general，保证回填后 moves 数组非空，
     * 也让「不限定 move」的检索有稳定语义。
     */
    public static Set<String> infer(String text) {
        Set<String> moves = new LinkedHashSet<>();
        moves.add(GENERAL.code);
        if (text == null || text.isBlank()) {
            return moves;
        }
        String blob = text.toLowerCase(Locale.ROOT);
        for (WritingMove move : values()) {
            if (!move.isSpecific()) {
                continue;
            }
            if (containsAny(blob, move.signals)) {
                moves.add(move.code);
            }
        }
        return moves;
    }

    /** 返回匹配到信号的标签码列表，顺序与枚举一致，供写入 metadata.moves。 */
    public static List<String> inferList(String text) {
        return new ArrayList<>(infer(text));
    }

    /**
     * 从原文片段中抽出承担指定修辞动作的真实句子。
     *
     * <p>这是「表达写法启发」的核心：给用户看的是文献里真实存在的句子（带 DOI 与 PDF 页码），
     * 而不是模型生成的范文，因此不存在句式幻觉，也能直接回原文核对。
     */
    public static List<String> signalSentences(String text, WritingMove move, int max) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank() || move == null || !move.isSpecific() || max <= 0) {
            return out;
        }
        String cleaned = text.replace('\n', ' ').replace('\r', ' ')
                .replaceAll("\\s{2,}", " ").trim();
        // 按句末标点切句；英文缩写（e.g. / et al.）造成的误切只会少给一句，不会伪造内容。
        String[] sentences = cleaned.split("(?<=[.!?。！？])\\s+(?=[A-Z(（0-9])|(?<=[。！？])");
        for (String sentence : sentences) {
            String s = sentence.trim();
            if (s.length() < 30 || s.length() > 400) {
                continue;
            }
            String lower = s.toLowerCase(Locale.ROOT);
            if (containsAny(lower, move.signals)) {
                out.add(s.length() > 320 ? s.substring(0, 320) + "…" : s);
                if (out.size() >= max) {
                    break;
                }
            }
        }
        return out;
    }

    /** 供前端下拉框 / 单元测试枚举全部可选值。 */
    public static List<WritingMove> all() {
        return Arrays.asList(values());
    }

    private static boolean containsAny(String blob, List<String> keywords) {
        for (String keyword : keywords) {
            if (blob.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
