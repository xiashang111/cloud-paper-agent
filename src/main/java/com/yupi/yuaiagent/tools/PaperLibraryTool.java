package com.yupi.yuaiagent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yupi.yuaiagent.paper.PaperLibraryService;
import com.yupi.yuaiagent.paper.PaperPageService;
import com.yupi.yuaiagent.paper.WritingModule;
import com.yupi.yuaiagent.paper.WritingMove;
import com.yupi.yuaiagent.paper.WritingPatternService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.List;

/**
 * 论文助手的文献库工具：全部在 JVM 内、直连云端 PG，不依赖任何 MCP Server 或本地 Zotero。
 *
 * <p>可靠性契约与 {@link PaperDiscoveryTool} 一致：捕获一切异常、返回可读文本，
 * 绝不让异常逃逸到 Spring AI 的 tool callback（否则会中断整轮对话）。
 */
@Slf4j
public class PaperLibraryTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PaperLibraryService library;
    private final PaperPageService pageService;
    private final WritingPatternService patternService;

    public PaperLibraryTool(PaperLibraryService library) {
        this(library, null, null);
    }

    public PaperLibraryTool(PaperLibraryService library, PaperPageService pageService) {
        this(library, pageService, null);
    }

    public PaperLibraryTool(PaperLibraryService library, PaperPageService pageService,
                            WritingPatternService patternService) {
        this.library = library;
        this.pageService = pageService;
        this.patternService = patternService;
    }

    @Tool(description = "从我自己的云端文献库按写作模块检索论文，返回文献卡片（标题/作者/年份/摘要片段/DOI），"
            + "不返回 PDF 全文。写引言、相关工作、方法、实验、讨论等模块前应先调用此工具。")
    public String searchLibrary(
            @ToolParam(description = "写作模块：intro / related_work / method / experiment / discussion，"
                    + "不确定时传 general 表示不过滤")
            String module,
            @ToolParam(description = "检索主题，建议用英文论文术语") String query,
            @ToolParam(description = "返回条数，1-10，默认 5") Integer topK) {
        try {
            int limit = (topK == null || topK <= 0) ? 5 : Math.min(topK, 10);
            List<PaperLibraryService.PaperCard> cards = library.search(module, query, limit);
            if (cards.isEmpty()) {
                return degraded("文献库中没有检索到相关资料（模块 " + WritingModule.from(module).code()
                        + "），或检索服务暂时不可用");
            }
            return PaperLibraryService.toJson(cards,
                    "以下来自「我的云端文献库」，可用于论文写作；摘要片段不足以支撑细节性论断，"
                            + "引用具体数据前请提示用户核对原文。");
        } catch (Exception e) {
            log.warn("[paper-library-tool] searchLibrary 异常: {}", e.toString());
            return degraded("检索工具内部异常（" + e.getClass().getSimpleName() + "）");
        }
    }

    @Tool(description = "按 DOI 从我的云端文献库读取指定论文的完整摘要与出处，只在需要该文献细节时调用，"
            + "不返回 PDF 全文")
    public String readPaperDetail(
            @ToolParam(description = "论文 DOI，例如 10.1101/2020.07.12.199554") String doi) {
        try {
            PaperLibraryService.PaperCard card = library.detail(doi);
            if (card == null) {
                return "我的文献库中没有 DOI 为 " + doi + " 的记录，请不要编造该文献的内容。";
            }
            return PaperLibraryService.toJson(List.of(card),
                    "这是我自己文献库中的一篇论文，以下是其元数据与摘要（非全文）；"
                            + "引用细节前请提示用户核对原文。");
        } catch (Exception e) {
            log.warn("[paper-library-tool] readPaperDetail 异常: {}", e.toString());
            return degraded("读取文献详情失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    @Tool(description = "第二级检索：从我自己的文献库 PDF 全文中检索带页码的原文证据，"
            + "返回「DOI + PDF 物理页码 + 原文片段」。建议先调用 searchLibrary 按标题/摘要/关键词"
            + "筛出相关文献，再把它的 DOI 传给本工具的 doi 参数做文献内页码定位。"
            + "需要引用论文中的具体方法、实验设置、数据或结论时调用；page 是 PDF 物理页码，"
            + "引用时务必连同页码一起说明，不要凭摘要臆测细节。")
    public String searchPaperPages(
            @ToolParam(description = "写作模块：intro / related_work / method / experiment / discussion，"
                    + "不确定时传 general")
            String module,
            @ToolParam(description = "检索主题或具体问题，建议带上英文术语") String query,
            @ToolParam(description = "返回条数，1-10，默认 5") Integer topK,
            @ToolParam(description = "可选，限定只查某一篇文献时传它的 DOI；不限制传空字符串") String doi) {
        if (pageService == null) {
            return degraded("页级全文索引未启用，无法提供页码级证据");
        }
        try {
            int limit = (topK == null || topK <= 0) ? 5 : Math.min(topK, 10);
            String doiFilter = doi == null ? "" : doi.trim();
            List<PaperPageService.Evidence> evidences =
                    pageService.searchEvidence(module, query, limit, doiFilter);
            String note = "以下来自「我的云端文献库」的 PDF 全文，page 为 PDF 物理页码（1 起算）；"
                    + "引用具体结论时请写出页码，并提示用户核对原文。";
            // 模型可能拿 discoverPapers 的公开 DOI 来过滤，库内根本没有对应页块。
            // 与其返回空结果逼模型编造，不如自动放宽为全库检索并如实说明。
            if (evidences.isEmpty() && !doiFilter.isBlank()) {
                evidences = pageService.searchEvidence(module, query, limit, "");
                note = "指定的 DOI 在我的 PDF 全文索引中没有命中，已自动改为全库检索；"
                        + "不要把这个 DOI 当作库内文献引用。" + note;
            }
            if (evidences.isEmpty()) {
                return degraded("PDF 全文中没有检索到相关页级证据（模块 "
                        + WritingModule.from(module).code() + "）");
            }
            return PaperPageService.toJson(evidences, note);
        } catch (Exception e) {
            log.warn("[paper-library-tool] searchPaperPages 异常: {}", e.toString());
            return degraded("页级检索工具内部异常（" + e.getClass().getSimpleName() + "）");
        }
    }

    @Tool(description = "按 DOI 读取我文献库中某篇论文指定 PDF 页的原文片段；page 传 0 表示从第一页开始读。"
            + "只在需要逐页核对原文时调用，返回内容仍是片段而非整篇 PDF。")
    public String readPaperPage(
            @ToolParam(description = "论文 DOI") String doi,
            @ToolParam(description = "PDF 物理页码，1 起算；传 0 读前几页") Integer page,
            @ToolParam(description = "最多返回片段数，1-10，默认 3") Integer limit) {
        if (pageService == null) {
            return degraded("页级全文索引未启用，无法读取 PDF 原文片段");
        }
        try {
            int safePage = (page == null || page < 0) ? 0 : page;
            int safeLimit = (limit == null || limit <= 0) ? 3 : Math.min(limit, 10);
            List<PaperPageService.Evidence> evidences = pageService.readPages(doi, safePage, safeLimit);
            if (evidences.isEmpty()) {
                return "我的文献库中没有 DOI 为 " + doi + " 的 PDF 全文片段"
                        + (safePage > 0 ? "（或没有第 " + safePage + " 页）" : "")
                        + "，请不要编造该文献的原文内容或页码。";
            }
            return PaperPageService.toJson(evidences,
                    "以下是该文献 PDF 的原文片段，page 为物理页码；引用前请核对原文。");
        } catch (Exception e) {
            log.warn("[paper-library-tool] readPaperPage 异常: {}", e.toString());
            return degraded("读取 PDF 页片段失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    @Tool(description = "第三级检索：当用户问「这句话怎么写 / 怎么表达 / 帮我找个说法」时调用。"
            + "按「写作模块 + 修辞功能 + 主题」从我自己的文献库 PDF 原文中抽取真实句式，"
            + "返回写法建议和带 DOI、PDF 页码的原句。句式是原文摘录，不是模型生成的范文，"
            + "不要改写后当成文献原话，也不要编造例句或页码。")
    public String suggestWritingPatterns(
            @ToolParam(description = "写作模块：intro / related_work / method / experiment / discussion，"
                    + "不确定时传 general") String module,
            @ToolParam(description = "修辞功能：gap(指出空白) / contribution(陈述贡献) / method(描述方法) "
                    + "/ comparison(对比基线) / result(报告结果) / limitation(说明局限) "
                    + "/ hedging(谨慎限定)；传 general 表示全部") String move,
            @ToolParam(description = "写作主题，建议用英文论文术语") String topic,
            @ToolParam(description = "最多检索多少页块，1-10，默认 8") Integer topK) {
        if (patternService == null) {
            return degraded("写法层未启用，无法提供可核验的原文句式");
        }
        try {
            int limit = (topK == null || topK <= 0) ? 8 : Math.min(topK, 10);
            WritingPatternService.PatternResult result =
                    patternService.suggest(module, move, topic, limit);
            return WritingPatternService.toJson(result);
        } catch (Exception e) {
            log.warn("[paper-library-tool] suggestWritingPatterns 异常: {}", e.toString());
            return degraded("写法层工具内部异常（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** 供前端下拉框复用的修辞功能清单，不暴露为工具（Agent 不需要枚举能力）。 */
    public static String movesCatalog() {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode arr = root.putArray("moves");
        for (WritingMove move : WritingMove.all()) {
            ObjectNode node = arr.addObject();
            node.put("code", move.code());
            node.put("label", move.label());
            node.put("hint", move.hint());
        }
        return root.toString();
    }

    /**
     * 导入能力刻意<b>不暴露为 @Tool</b>：写操作必须走带 {@code X-Admin-Token} 的
     * {@code POST /library/import} / {@code /library/pages/import}。
     * 若挂成工具，任何一句对话都能让模型自行往文献库写数据；实测模型还会在
     * discoverPapers 之后擅自调用它，把公开候选误当库内文献写入。
     * 方法保留供批处理脚本或管理端复用，但不进入 Agent 的工具集。
     */
    public String importPapers(String papersJson, String source) {
        try {
            JsonNode root = MAPPER.readTree(papersJson == null ? "" : papersJson);
            JsonNode array = root.isArray() ? root : root.path("papers");
            if (!array.isArray() || array.isEmpty()) {
                return "未提供有效的文献卡片数组，未执行导入。";
            }
            List<com.yupi.yuaiagent.paper.PaperRecord> records = new java.util.ArrayList<>();
            for (JsonNode node : array) {
                com.yupi.yuaiagent.paper.PaperRecord record =
                        MAPPER.treeToValue(node, com.yupi.yuaiagent.paper.PaperRecord.class);
                // discoverPapers / OpenAlex 用 abstractSnippet 字段名，这里做兼容映射
                if ((record.getAbstractText() == null || record.getAbstractText().isBlank())
                        && node.hasNonNull("abstractSnippet")) {
                    record.setAbstractText(node.path("abstractSnippet").asText());
                }
                if ((record.getDoi() == null || record.getDoi().isBlank())
                        && node.hasNonNull("doi")) {
                    record.setDoi(node.path("doi").asText());
                }
                records.add(record);
            }
            PaperLibraryService.ImportResult result = library.importPapers(records, source);
            ObjectNode out = MAPPER.createObjectNode();
            out.put("total", result.total());
            out.put("inserted", result.inserted());
            out.put("skipped", result.skipped());
            out.put("batchId", result.batchId());
            if (!result.errors().isEmpty()) {
                var errs = out.putArray("errors");
                result.errors().forEach(errs::add);
            }
            out.put("note", "已写入我的云端文献库；若含 errors，可用同一批数据重放修复。");
            return out.toString();
        } catch (Exception e) {
            log.warn("[paper-library-tool] importPapers 异常: {}", e.toString());
            return "导入失败：" + e.getMessage() + "。请检查 JSON 格式，不要声称文献已入库。";
        }
    }

    private static String degraded(String reason) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("count", 0);
        root.put("status", "unavailable");
        root.put("reason", reason);
        root.put("instruction", "请不要编造任何论文标题、作者、年份、DOI、PDF 页码或原文内容；"
                + "尤其禁止根据期刊卷期页码推测 PDF 物理页码。"
                + "改为如实告知用户本次没有检索到可核验的页级证据，"
                + "并提示稍后重试或通过管理接口导入文献。");
        return root.toString();
    }
}
