package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 表达写法启发：把「模块检索」从「找文献引用」推进到「看别人这句话怎么写」。
 *
 * <p>三级检索的落点：
 * <ol>
 *     <li>文献级：{@link PaperLibraryService#search} 按标题 / 摘要 / 关键词找相关论文；</li>
 *     <li>页块级：{@link PaperPageService#searchEvidence} 按模块 + 主题找带 PDF 页码的原文片段；</li>
 *     <li>修辞级：本服务按 {@link WritingMove} 从真实原文中抽出承担同一修辞动作的句子。</li>
 * </ol>
 *
 * <p>关键取舍：句式<b>不交给模型生成</b>。输出的是文献里确实存在的句子，
 * 附 DOI 与 PDF 物理页码，用户可直接回原文核对；中文 hint 是规则预置的写作建议，
 * 不是对文献内容的解释。因此这个能力不产生新的幻觉面，反而复用已有的引用可信性链路。
 *
 * <p>没有命中证据时返回结构化降级结果，明确告诉 Agent 不要编造句式。
 */
public class WritingPatternService {

    private static final Logger log = LoggerFactory.getLogger(WritingPatternService.class);

    private static final int MAX_EVIDENCE = 10;
    private static final int MAX_EXAMPLES_PER_MOVE = 6;
    private static final int MAX_SENTENCES_PER_EVIDENCE = 2;
    private static final int MAX_TOPIC_CHARS = 300;

    private final PaperLibraryService library;
    private final PaperPageService pageService;

    public WritingPatternService(PaperPageService pageService) {
        this(null, pageService);
    }

    public WritingPatternService(PaperLibraryService library, PaperPageService pageService) {
        this.library = library;
        this.pageService = pageService;
    }

    /** 一条真实原文句式，页码来自 PDF 物理页，与引用卡片口径一致。 */
    public record PatternExample(String doi, String title, int page,
                                 String sentence, List<String> moves) {
    }

    /** 某个修辞动作的表达卡片：写法建议 + 可核验的真实例句。 */
    public record PatternCard(String move, String label, String hint,
                              List<PatternExample> examples, int paperCount) {
    }

    public record PatternResult(String status, String module, String move, String topic,
                                List<PatternCard> cards, int evidenceCount, String note) {
    }

    /**
     * @param move 具体 move 只出一张卡；general 时对同一批页块按全部 move 出多张卡，
     *             只保留确实抽到句子的卡，避免给空模板。
     */
    public PatternResult suggest(String module, String move, String topic, int limit) {
        String safeTopic = topic == null ? "" : topic.trim();
        if (safeTopic.isBlank()) {
            return empty("EMPTY_TOPIC", module, move, "", "主题不能为空，请说明想写哪方面的内容。");
        }
        if (safeTopic.length() > MAX_TOPIC_CHARS) {
            safeTopic = safeTopic.substring(0, MAX_TOPIC_CHARS);
        }
        if (pageService == null) {
            return empty("UNAVAILABLE", module, move, safeTopic,
                    "页级全文索引未启用，无法提供可核验的原文句式。");
        }

        WritingModule targetModule = WritingModule.from(module);
        WritingMove targetMove = WritingMove.from(move);
        int topK = Math.max(1, Math.min(limit <= 0 ? MAX_EVIDENCE : limit, MAX_EVIDENCE));
        // L1 文献级 → L2 页块级（含 move 过滤与聚焦重排）由 CascadeRetriever 统一编排，
        // L3 修辞级在本服务内完成：从真实原文抽承担同一表达动作的句子。
        CascadeRetriever.CascadeResult cascade = new CascadeRetriever(library, pageService)
                .retrieve(targetModule.code(),
                        targetMove.isSpecific() ? targetMove.code() : null,
                        safeTopic, 5, topK);
        List<PaperPageService.Evidence> evidences = cascade.evidences();
        if (evidences == null || evidences.isEmpty()) {
            return empty("NO_SOURCE", targetModule.code(), targetMove.code(), safeTopic,
                    "我的文献库 PDF 全文中没有检索到该主题、该模块下的相关原文片段，"
                            + "未生成句式卡片，请勿编造例句。");
        }

        List<WritingMove> wanted = targetMove.isSpecific()
                ? List.of(targetMove)
                : Arrays.stream(WritingMove.values()).filter(WritingMove::isSpecific).toList();
        List<PatternCard> cards = new ArrayList<>();
        for (WritingMove candidate : wanted) {
            PatternCard card = buildCard(candidate, evidences);
            if (card != null && !card.examples().isEmpty()) {
                cards.add(card);
            }
        }

        String status = cards.isEmpty() ? "NO_PATTERN" : "OK";
        String note = "以下句式逐字摘自「我的云端文献库」PDF 全文，page 为 PDF 物理页码（1 起算）；"
                + "hint 是通用写作建议，不代表文献作者的观点。"
                + (status.equals("NO_PATTERN")
                ? " 本轮页块中没有出现目标修辞动作的典型信号句，未生成模板，请勿编造。"
                : " 引用或改写前请按 DOI 与页码核对原文。");
        return new PatternResult(status, targetModule.code(), targetMove.code(), safeTopic,
                cards, evidences.size(), note);
    }

    private PatternCard buildCard(WritingMove move, List<PaperPageService.Evidence> evidences) {
        List<PatternExample> examples = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> dois = new LinkedHashSet<>();
        Map<String, Integer> perPaper = new HashMap<>();
        for (PaperPageService.Evidence evidence : evidences) {
            String doi = evidence.doi() == null ? "" : evidence.doi();
            // 向量检索常把同一篇论文的连续页块全部排在前面；限制每篇贡献的句子数，
            // 让句式卡片尽量覆盖多篇文献的写法，而不是一篇论文刷屏。
            if (perPaper.getOrDefault(doi, 0) >= MAX_SENTENCES_PER_EVIDENCE) {
                continue;
            }
            List<String> sentences = WritingMove.signalSentences(
                    evidence.snippet(), move, MAX_SENTENCES_PER_EVIDENCE);
            for (String sentence : sentences) {
                String key = doi + "|" + evidence.page() + "|" + sentence;
                if (!seen.add(key)) {
                    continue;
                }
                examples.add(new PatternExample(doi, evidence.title(),
                        evidence.page(), sentence, evidence.moves()));
                dois.add(doi);
                perPaper.merge(doi, 1, Integer::sum);
                if (perPaper.get(doi) >= MAX_SENTENCES_PER_EVIDENCE
                        || examples.size() >= MAX_EXAMPLES_PER_MOVE) {
                    break;
                }
            }
            if (examples.size() >= MAX_EXAMPLES_PER_MOVE) {
                break;
            }
        }
        return new PatternCard(move.code(), move.label(), move.hint(), examples, dois.size());
    }

    private static PatternResult empty(String status, String module, String move,
                                       String topic, String note) {
        return new PatternResult(status, WritingModule.from(module).code(),
                WritingMove.from(move).code(), topic, List.of(), 0, note);
    }

    /** 工具 / HTTP 接口共用的结构化输出；降级结果同样带 status 与 instruction。 */
    public static String toJson(PatternResult result) {
        ObjectMapper m = new ObjectMapper();
        ObjectNode root = m.createObjectNode();
        root.put("status", result.status());
        root.put("module", result.module());
        root.put("move", result.move());
        root.put("topic", result.topic());
        root.put("evidenceCount", result.evidenceCount());
        root.put("note", result.note());
        if (!"OK".equals(result.status())) {
            root.put("instruction", "不要编造任何论文句式、DOI 或 PDF 页码；"
                    + "如实告知用户本次没有可核验的原文表达样本，并建议换个主题或先导入相关 PDF。");
        }
        ArrayNode cards = root.putArray("cards");
        for (PatternCard card : result.cards()) {
            ObjectNode c = cards.addObject();
            c.put("move", card.move());
            c.put("label", card.label());
            c.put("hint", card.hint());
            c.put("paperCount", card.paperCount());
            ArrayNode examples = c.putArray("examples");
            for (PatternExample e : card.examples()) {
                ObjectNode ex = examples.addObject();
                ex.put("doi", e.doi());
                ex.put("title", e.title());
                ex.put("page", e.page());
                ex.put("sentence", e.sentence());
                ArrayNode moves = ex.putArray("moves");
                if (e.moves() != null) {
                    e.moves().forEach(moves::add);
                }
            }
        }
        return root.toString();
    }
}
