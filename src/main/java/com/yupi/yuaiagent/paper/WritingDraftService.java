package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 结构化写作草稿：把「对话」变成「可带走的产物」。
 *
 * <p>职责边界刻意收紧：
 * <ul>
 *     <li>LLM 只写段落正文和它引用的 DOI 列表，且 DOI 必须来自本次检索到的文献卡片；</li>
 *     <li>服务端用 {@link CitationVerifier} 反查 papers 表，剔除库内不存在的 DOI；</li>
 *     <li>引用卡片、BibTeX、Markdown 全部由 Java 依据数据库元数据确定性生成，
 *         绝不让模型代写作者/年份/期刊，避免字段级幻觉。</li>
 * </ul>
 *
 * <p>库内没有相关文献、LLM 解析失败、数据库不可用时都返回结构化的降级结果，
 * 宁可少给内容也不编造引用。
 */
public class WritingDraftService {

    private static final Logger log = LoggerFactory.getLogger(WritingDraftService.class);
    private static final int MAX_SOURCE_CARDS = 5;
    private static final int MAX_EVIDENCE = 8;
    private static final int MAX_PARAGRAPHS = 4;
    private static final int MAX_TEXT_CHARS = 1500;
    private static final int MAX_TOPIC_CHARS = 300;

    private static final String SYSTEM_PROMPT = """
            你是一名严谨的学术论文写作助手。你只能基于用户提供的真实文献卡片撰写草稿。
            严禁编造论文标题、作者、年份、DOI 或文献中不存在的数据与结论。
            用中文写作，语气保持学术严谨；引用具体结论时提醒读者核对原文。
            """;

    private final PaperLibraryService library;
    private final PaperPageService pageService;
    private final CitationVerifier verifier;
    private final ChatClient chatClient;
    private final ObjectMapper mapper = new ObjectMapper();

    public WritingDraftService(PaperLibraryService library, PaperPageService pageService,
                               CitationVerifier verifier, ChatModel chatModel) {
        this.library = library;
        this.pageService = pageService;
        this.verifier = verifier;
        this.chatClient = ChatClient.builder(chatModel).build();
    }

    /** 兼容无页级索引的装配（本地调试 / 单元测试）。 */
    public WritingDraftService(PaperLibraryService library, CitationVerifier verifier,
                               ChatModel chatModel) {
        this(library, null, verifier, chatModel);
    }

    public record Paragraph(String section, String text, List<String> doiRefs) {
    }

    /** @param pages 该文献在本轮页级证据中命中的 PDF 物理页码，空列表表示暂无页级证据 */
    public record CitationView(int index, String doi, String title, List<String> authors,
                               Integer year, String venue, String url, List<Integer> pages) {
    }

    /** 页级原文证据：页码与片段均来自云端向量库，不由模型生成。 */
    public record EvidenceView(String doi, String title, int page, int chunkIndex,
                               String snippet, Double similarity) {
    }

    public record DraftResult(String status, String module, String topic,
                              List<Paragraph> paragraphs, List<CitationView> citations,
                              String bibtex, String markdown,
                              List<String> rejectedDois, int sourceCount,
                              int evidenceCount, List<EvidenceView> evidence, String note) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DraftOutline {
        public List<Paragraph> paragraphs = List.of();
    }

    /** 生成按写作模块组织的草稿。任何失败都返回可读的降级结果，不抛异常到 Controller。 */
    public DraftResult generate(String module, String topic, String instructions) {
        WritingModule target = WritingModule.from(module);
        String safeTopic = topic == null ? "" : topic.trim();
        if (safeTopic.isBlank()) {
            return empty("EMPTY_TOPIC", target, "主题不能为空", 0);
        }
        if (safeTopic.length() > MAX_TOPIC_CHARS) {
            safeTopic = safeTopic.substring(0, MAX_TOPIC_CHARS);
        }

        // 分级检索：L1 标题/摘要/关键词筛文献 → L2 按模块找带 PDF 页码的原文片段。
        // 编排逻辑收敛在 CascadeRetriever，异常降级、聚焦重排、命中轨迹都在那里统一处理。
        CascadeRetriever.CascadeResult cascade = new CascadeRetriever(library, pageService)
                .retrieve(target.code(), null, safeTopic, MAX_SOURCE_CARDS, MAX_EVIDENCE);
        List<PaperLibraryService.PaperCard> cards = cascade.papers();
        List<PaperPageService.Evidence> evidences = cascade.evidences();
        if (cards.isEmpty()) {
            return empty("NO_SOURCE", target,
                    "云端文献库中没有检索到与「" + safeTopic + "」相关的资料，未生成草稿，避免编造引用。", 0);
        }

        String raw = null;
        try {
            raw = chatClient.prompt()
                    .system(SYSTEM_PROMPT)
                    .user(buildUserPrompt(target, safeTopic, instructions, cards, evidences))
                    .call()
                    .content();
        } catch (Exception e) {
            log.warn("[writing-draft] 模型调用失败: {}", e.toString());
        }
        DraftOutline outline = parseOutline(raw);
        List<Paragraph> paragraphs = outline == null ? List.of() : sanitize(outline.paragraphs);
        // 模型不可用时仍把本次检索到的文献交给校验器，用户至少能拿到可核验的参考文献列表
        List<String> fallbackDois = outline == null
                ? cards.stream().map(PaperLibraryService.PaperCard::doi)
                        .filter(doi -> doi != null && !doi.isBlank()).toList()
                : List.of();
        return assemble(target, safeTopic, cards, paragraphs, outline == null, fallbackDois,
                PaperPageService.pageHints(evidences), evidences, cascade.trace());
    }

    /**
     * 包级可见的纯组装逻辑，便于不依赖 LLM / 外网的单元测试：
     * 校验 DOI、剔除幻觉引用、生成引用卡片与导出文本。
     */
    DraftResult assemble(WritingModule module, String topic,
                         List<PaperLibraryService.PaperCard> cards,
                         List<Paragraph> paragraphs, boolean llmFailed,
                         List<String> fallbackDois) {
        return assemble(module, topic, cards, paragraphs, llmFailed, fallbackDois,
                Map.of(), List.of());
    }

    DraftResult assemble(WritingModule module, String topic,
                         List<PaperLibraryService.PaperCard> cards,
                         List<Paragraph> paragraphs, boolean llmFailed,
                         List<String> fallbackDois,
                         Map<String, Set<Integer>> pageHints,
                         List<PaperPageService.Evidence> evidences) {
        return assemble(module, topic, cards, paragraphs, llmFailed, fallbackDois,
                pageHints, evidences, "");
    }

    DraftResult assemble(WritingModule module, String topic,
                         List<PaperLibraryService.PaperCard> cards,
                         List<Paragraph> paragraphs, boolean llmFailed,
                         List<String> fallbackDois,
                         Map<String, Set<Integer>> pageHints,
                         List<PaperPageService.Evidence> evidences,
                         String retrievalTrace) {
        List<String> claimed = new ArrayList<>();
        if (fallbackDois != null) {
            claimed.addAll(fallbackDois);
        }
        for (Paragraph paragraph : paragraphs) {
            claimed.addAll(paragraph.doiRefs());
        }
        // 页码从页级证据确定性注入：模型只负责写 DOI，不负责写页码
        CitationVerifier.Verification verification = verifier.verify(claimed, pageHints);

        Set<String> accepted = new LinkedHashSet<>();
        for (CitationVerifier.Citation citation : verification.citations()) {
            accepted.add(CitationVerifier.normalize(citation.doi()).toLowerCase(Locale.ROOT));
        }

        List<Paragraph> cleaned = new ArrayList<>();
        for (Paragraph paragraph : paragraphs) {
            List<String> kept = new ArrayList<>();
            for (String doi : paragraph.doiRefs()) {
                String normalized = CitationVerifier.normalize(doi).toLowerCase(Locale.ROOT);
                if (accepted.contains(normalized) && !kept.contains(doi)) {
                    kept.add(doi);
                }
            }
            cleaned.add(new Paragraph(paragraph.section(), paragraph.text(), kept));
        }

        List<CitationView> views = new ArrayList<>();
        List<CitationVerifier.Citation> citations = verification.citations();
        for (int i = 0; i < citations.size(); i++) {
            CitationVerifier.Citation c = citations.get(i);
            views.add(new CitationView(i + 1, c.doi(), c.title(), c.authors(),
                    c.year(), c.venue(), c.url(), c.pages()));
        }

        List<EvidenceView> evidenceViews = new ArrayList<>();
        if (evidences != null) {
            for (PaperPageService.Evidence e : evidences) {
                evidenceViews.add(new EvidenceView(e.doi(), e.title(), e.page(),
                        e.chunkIndex(), e.snippet(), e.similarity()));
            }
        }

        String note = buildNote(llmFailed, verification, cards.size(), evidenceViews.size(),
                retrievalTrace);
        String status = llmFailed ? "LLM_UNAVAILABLE" : "OK";
        return new DraftResult(status, module.code(), topic, cleaned, views,
                verifier.bibtex(citations), verifier.markdown(citations),
                verification.rejected(), cards.size(), evidenceViews.size(),
                evidenceViews, note);
    }

    private String buildUserPrompt(WritingModule module, String topic, String instructions,
                                   List<PaperLibraryService.PaperCard> cards,
                                   List<PaperPageService.Evidence> evidences) {
        StringBuilder sb = new StringBuilder();
        sb.append("请为论文「").append(module.description()).append("」模块撰写草稿。\n");
        sb.append("写作主题：").append(topic).append('\n');
        if (instructions != null && !instructions.isBlank()) {
            sb.append("补充要求：").append(instructions.trim().substring(0,
                    Math.min(300, instructions.trim().length()))).append('\n');
        }
        sb.append("\n以下是我的云端文献库中检索到的真实文献，只能引用这些 DOI：\n");
        for (int i = 0; i < cards.size(); i++) {
            PaperLibraryService.PaperCard c = cards.get(i);
            sb.append('[').append(i + 1).append("] DOI: ").append(c.doi()).append('\n');
            sb.append("    标题: ").append(c.title()).append('\n');
            if (c.year() != null) {
                sb.append("    年份: ").append(c.year()).append('\n');
            }
            if (c.abstractText() != null && !c.abstractText().isBlank()) {
                sb.append("    摘要片段: ").append(truncate(c.abstractText(), 400)).append('\n');
            }
        }
        if (evidences != null && !evidences.isEmpty()) {
            sb.append("\n以下是从这些论文的 PDF 全文中检索到的页级原文证据，"
                    + "page 为 PDF 物理页码，可用于支撑具体方法、结论或数据：\n");
            for (int i = 0; i < evidences.size(); i++) {
                PaperPageService.Evidence e = evidences.get(i);
                sb.append("[E").append(i + 1).append("] DOI: ").append(e.doi())
                        .append(" | p.").append(e.page()).append('\n');
                sb.append("    原文片段: ").append(truncate(e.snippet(), 500)).append('\n');
            }
        }
        sb.append("""

                要求：
                1. 输出 2 至 3 个段落，每段包含 section 小标题和 text 正文。
                2. 每段的 doiRefs 列出该段引用的文献 DOI，必须逐字来自上面的文献列表；
                   不得改写、缩写或编造 DOI。没有文献支撑的段落 doiRefs 留空数组，不要硬凑引用。
                3. 引用页级原文片段中的方法或结论时，仅使用片段中确实出现的信息；
                   不要自行编写页码，页码由服务端在引用列表中依据检索结果自动标注。
                4. 不要声称文献包含摘要片段与原文片段都未提及的具体数据或结论。
                5. 不要输出 BibTeX、参考文献列表或任何解释性文字，只输出如下 JSON：
                   {"paragraphs":[{"section":"...","text":"...","doiRefs":["10.x/..."]}]}
                """);
        return sb.toString();
    }

    private DraftOutline parseOutline(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            log.warn("[writing-draft] 模型输出中未找到 JSON 对象");
            return null;
        }
        try {
            return mapper.readValue(raw.substring(start, end + 1), DraftOutline.class);
        } catch (Exception e) {
            log.warn("[writing-draft] 解析草稿 JSON 失败: {}", e.toString());
            return null;
        }
    }

    private static List<Paragraph> sanitize(List<Paragraph> paragraphs) {
        List<Paragraph> result = new ArrayList<>();
        if (paragraphs == null) {
            return result;
        }
        for (Paragraph p : paragraphs) {
            if (p == null || result.size() >= MAX_PARAGRAPHS) {
                continue;
            }
            String text = p.text() == null ? "" : truncate(p.text(), MAX_TEXT_CHARS);
            String section = p.section() == null ? "段落" : truncate(p.section(), 80);
            List<String> refs = p.doiRefs() == null ? List.of()
                    : new ArrayList<>(p.doiRefs().subList(0, Math.min(10, p.doiRefs().size())));
            if (!text.isBlank()) {
                result.add(new Paragraph(section, text, refs));
            }
        }
        return result;
    }

    private static DraftResult empty(String status, WritingModule module, String note, int sourceCount) {
        return new DraftResult(status, module.code(), "", List.of(), List.of(),
                "", "", List.of(), sourceCount, 0, List.of(), note);
    }

    private static String buildNote(boolean llmFailed, CitationVerifier.Verification v,
                                    int sourceCount, int evidenceCount, String retrievalTrace) {
        StringBuilder sb = new StringBuilder();
        if (retrievalTrace != null && !retrievalTrace.isBlank()) {
            sb.append("检索轨迹：").append(retrievalTrace).append("。");
        }
        sb.append("本次检索到 ").append(sourceCount).append(" 篇库内文献");
        if (evidenceCount > 0) {
            sb.append("、").append(evidenceCount).append(" 条带页码的 PDF 原文证据");
        } else {
            sb.append("（本次未命中页级全文证据）");
        }
        sb.append("；");
        if (llmFailed) {
            sb.append("草稿生成服务暂不可用，仅返回可核验的参考文献列表，未生成正文。");
        } else {
            sb.append("正文由模型基于这些文献撰写，引用已逐条反查云端文献库。");
        }
        if (!v.available()) {
            sb.append(" 数据库暂不可用，引用校验未完成，请勿直接引用本次结果。");
        } else if (!v.rejected().isEmpty()) {
            sb.append(" 已剔除 ").append(v.rejected().size()).append(" 个库内不存在的 DOI。");
        }
        sb.append(" 引用具体数据或结论前请核对原文。");
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
