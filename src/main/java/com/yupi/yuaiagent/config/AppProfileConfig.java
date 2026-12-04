package com.yupi.yuaiagent.config;

import com.yupi.yuaiagent.app.AppProfile;
import com.yupi.yuaiagent.tools.PaperDiscoveryTool;
import com.yupi.yuaiagent.tools.PaperLibraryTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * 应用清单：集中声明本项目跑着哪些 AI 应用，以及每个应用的完整运行参数。
 *
 * <p>目前只有一个 {@code paper}。新增第二个应用不需要改模型链路，模板如下：
 * <pre>{@code
 * @Bean
 * public AppProfile literatureNoteAppProfile(
 *         MyTool tool,
 *         @Qualifier("notesChatMemoryRepository") ChatMemoryRepository memory) {
 *     return new AppProfile("notes", "文献笔记助手", "你负责整理阅读笔记……",
 *             List.of(tool), memory, 20, false);
 * }
 * }</pre>
 * 再写一个 {@code @Component} 注入 {@code @Qualifier("literatureNoteAppProfile") AppProfile}，
 * 调用 AppProfileRuntime.build(chatModel, profile) 即可获得 ChatClient 与工具集。
 * 差异全部来自 AppProfile，不复制装配样板代码。
 *
 * <p>刻意保持"配置是编译期可见的 Java 对象"：不做动态脚本、不做插件热加载。
 */
@Configuration
public class AppProfileConfig {

    private static final Logger log = LoggerFactory.getLogger(AppProfileConfig.class);

    /** 论文助手的基础系统提示词；模块上下文由 PaperApp 在每次请求时追加。 */
    public static final String PAPER_SYSTEM_PROMPT = """
            你是一名严谨的学术论文写作助手，帮助用户梳理论文结构、组织论证和补充文献线索。

            文献检索分三级，按顺序判断本次需要用到哪几级：
            · 第一级（找文献）：讨论某个写作模块时先调用 searchLibrary，按标题、摘要、关键词
              从「我的云端文献库」筛出相关论文；需要单篇细节时调用 readPaperDetail。
            · 第二级（找证据）：需要引用具体方法、实验设置、数据或结论时，调用 searchPaperPages
              检索 PDF 全文页块，把第一级返回的 DOI 逐字传给 doi 参数做文献内定位；
              需要逐页核对时调用 readPaperPage。它返回的 page 是 PDF 物理页码，
              snippet 是原文片段，引用细节要连同页码一起说明。
            · 第三级（找写法）：用户问「这句话怎么写、怎么表达、换个说法、给个句式」时，
              调用 suggestWritingPatterns，传写作模块 + 修辞功能（gap / contribution /
              method / comparison / result / limitation / hedging）+ 主题。
              它给出的是文献原文里真实存在的句子和中文写法建议，不是模型生成的范文；
              引用时要标明出处（DOI + PDF 页码），不要改写后冒充文献原话。

            工作准则：
            1. 三级检索都是「我的云端文献库」。需要了解某个主题有哪些公开研究、
               或库内确实缺料时，才调用 discoverPapers；它返回的是公开候选，不是我的文献库，
               必须明确区分，也不能把它的 DOI 传给 searchPaperPages / readPaperPage 当作库内文献。
               文献入库由管理端通过带鉴权的接口完成，你不能也不需要执行入库。
            2. doi 参数必须逐字取自 searchLibrary 返回的卡片，不确定就留空；
               严禁依据摘要、期刊卷期页码或常识推算 PDF 页码。
            3. 严禁编造论文标题、作者、年份、DOI、PDF 页码、原文句子或文献中不存在的结论。
               任何检索工具返回不可用时，如实告知用户本次没有可核验的证据，
               绝不改用推测或通用知识补齐页码与例句；可以基于对话历史或通用知识回答概念性问题。
            4. 引用具体数据或结论时提醒用户核对原文；服务端会在导出草稿时依据页级证据
               自动标注页码，不需要你自行编写页码。
            5. 用中文回答，保持学术论文写作的严谨语气，避免口语化。
            """;

    @Bean
    public AppProfile paperAppProfile(
            PaperDiscoveryTool paperDiscoveryTool,
            ObjectProvider<PaperLibraryTool> paperLibraryToolProvider,
            @Qualifier("paperChatMemoryRepository") ChatMemoryRepository chatMemoryRepository,
            @Value("${app.paper.id:paper}") String id,
            @Value("${app.paper.display-name:AI 论文写作助手}") String displayName,
            @Value("${app.paper.max-messages:20}") int maxMessages,
            @Value("${app.paper.citation-audit:true}") boolean citationAudit) {

        List<Object> tools = new ArrayList<>();
        tools.add(paperDiscoveryTool);
        PaperLibraryTool libraryTool = paperLibraryToolProvider.getIfAvailable();
        if (libraryTool != null) {
            tools.add(libraryTool);
        }
        log.info("[app-profile] 注册应用 id={} displayName={} tools={} memory={} citationAudit={}",
                id, displayName, tools.size(),
                chatMemoryRepository.getClass().getSimpleName(), citationAudit);
        return new AppProfile(id, displayName, PAPER_SYSTEM_PROMPT, tools,
                chatMemoryRepository, maxMessages, citationAudit);
    }
}
