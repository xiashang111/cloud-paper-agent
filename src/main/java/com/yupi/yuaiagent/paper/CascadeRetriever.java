package com.yupi.yuaiagent.paper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 分级（级联）检索编排器：把「找哪几篇 → 找第几页 → 找哪种写法」显式串成一条管线。
 *
 * <p>为什么不挂 {@code QuestionAnswerAdvisor}：QAA 只接一个 VectorStore、只检索一次、
 * 固定模板，且本项目自研的 {@code CloudBaseHttpVectorStore} 不支持 filterExpression，
 * 会把恋爱语料、摘要块、页块混在一起召回；它注入的纯文本还不经过 CitationVerifier。
 * 这里把检索顺序放在服务层，参数、阈值、每层命中数都可观测、可单测、可替换。
 *
 * <p>两级之间只做<b>重排</b>不做硬过滤：第一级摘要/标题/关键词筛出的 DOI 作为聚焦集合，
 * 让第二级页块中属于这些文献的证据排在前面。硬过滤会放大第一级规则漏判的代价，
 * 而重排既用到了一级结果，又保留全库兜底能力，且全程只有 2 次 embedding 调用。
 * 第三级由 {@link WritingPatternService} 在页块上按 {@link WritingMove} 抽句式完成。
 */
public class CascadeRetriever {

    private static final Logger log = LoggerFactory.getLogger(CascadeRetriever.class);

    private final PaperLibraryService library;
    private final PaperPageService pageService;

    public CascadeRetriever(PaperLibraryService library, PaperPageService pageService) {
        this.library = library;
        this.pageService = pageService;
    }

    public record CascadeResult(List<PaperLibraryService.PaperCard> papers,
                                List<PaperPageService.Evidence> evidences,
                                String trace) {
    }

    /**
     * @param move 第三级修辞功能码；传 null / general 表示按主题检索页块、不按写法过滤
     */
    public CascadeResult retrieve(String module, String move, String topic,
                                  int paperLimit, int evidenceLimit) {
        // ===== L1：标题 / 摘要 / 关键词（已一起写入摘要向量）筛选相关文献 =====
        List<PaperLibraryService.PaperCard> papers = List.of();
        try {
            List<PaperLibraryService.PaperCard> found =
                    library == null ? null : library.search(module, topic, paperLimit);
            if (found != null) {
                papers = found;
            }
        } catch (Exception e) {
            log.warn("[cascade] L1 文献级检索失败，继续走 L2 全库页块: {}", e.toString());
        }

        Set<String> focus = new LinkedHashSet<>();
        for (PaperLibraryService.PaperCard card : papers) {
            if (card != null && card.doi() != null && !card.doi().isBlank()) {
                focus.add(card.doi().trim().toLowerCase(Locale.ROOT));
            }
        }

        // ===== L2：按写作模块（+ 可选 move）检索带 PDF 物理页码的原文片段 =====
        List<PaperPageService.Evidence> evidences = List.of();
        if (pageService != null) {
            try {
                List<PaperPageService.Evidence> found = pageService.searchEvidence(
                        module, move, topic, evidenceLimit, "");
                if (found != null) {
                    evidences = reorderByFocus(found, focus);
                }
            } catch (Exception e) {
                log.warn("[cascade] L2 页块级检索失败: {}", e.toString());
            }
        }

        long focused = evidences.stream()
                .filter(e -> e != null && focus.contains(normalize(e.doi()))).count();
        String trace = "L1 文献级 " + papers.size() + " 篇 → L2 页块级 " + evidences.size()
                + " 块（其中聚焦文献 " + focused + " 块）"
                + (move == null || move.isBlank() || "general".equalsIgnoreCase(move)
                ? " → L3 不限定修辞功能" : " → L3 move=" + move);
        log.info("[cascade] {}", trace);
        return new CascadeResult(papers, evidences, trace);
    }

    /** 聚焦文献的页块优先，其余保持向量相似度顺序；稳定重排，不丢弃任何证据。 */
    public static List<PaperPageService.Evidence> reorderByFocus(
            List<PaperPageService.Evidence> evidences, Set<String> focusDois) {
        if (evidences == null || evidences.isEmpty() || focusDois == null || focusDois.isEmpty()) {
            return evidences == null ? List.of() : evidences;
        }
        List<PaperPageService.Evidence> focused = new ArrayList<>();
        List<PaperPageService.Evidence> rest = new ArrayList<>();
        for (PaperPageService.Evidence e : evidences) {
            if (e != null && focusDois.contains(normalize(e.doi()))) {
                focused.add(e);
            } else {
                rest.add(e);
            }
        }
        focused.addAll(rest);
        return focused;
    }

    private static String normalize(String doi) {
        return doi == null ? "" : doi.trim().toLowerCase(Locale.ROOT);
    }
}
