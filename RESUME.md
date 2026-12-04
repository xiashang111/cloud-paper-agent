# 简历版项目描述

> 可直接复制到简历「项目经历」；方括号内容按实际情况替换。

---

## 云端 AI 论文写作助手（个人项目 / 已上线）

**角色**：独立设计与开发　　**时间**：2026.09 – 2026.12

**技术栈**：Java 21、Spring Boot 3.4.4、Spring AI 1.0.0 / Spring AI Alibaba、DashScope（qwen-plus / text-embedding-v2）、Tool Calling、SSE、腾讯云 CloudBase（CloudRun + PostgreSQL/pgvector + 静态托管）、Vue 3 + Vite、Zotero Web API v3、OpenAlex / Crossref、PyMuPDF

**项目简介**：面向研究生论文写作的 Agent 化写作辅助系统。以个人 Zotero 文献库为事实来源，把「检索文献 → 定位 PDF 原文证据 → 组织论证 → 输出带可核验引用的章节草稿」做成可追溯流水线；前端已公开部署，后端与数据层完全运行在云端。

### 主要工作

- **Agent 编排与信任边界**：用 `AppProfile` 声明式装配提示词、只读工具集、会话记忆与核验开关，替代散落在各处的 ChatClient 配置；明确「写章节 / 查原文页码走自建库，库内缺料或查公开研究走 OpenAlex→Crossref，公开候选不入库」的决策边界。**写库、灌页块、同步全部收归带 Token 的管理接口，模型无写权限**，杜绝模型擅自入库与编造文献。
- **三级级联检索**（非单层向量召回）：实现 `CascadeRetriever` 显式编排 L1 标题/摘要/关键词向量筛文献 → L2 按写作模块 + 修辞功能检索 PDF 页块（返回 DOI + 物理页码 + 原文） → L3 从真实原文抽同类句式；L1 结果只重排不硬过滤，避免规则漏判误杀证据，两次 embedding 完成全链路并回传检索轨迹供审计。
- **引用可信性闭环**：设计服务端 `CitationVerifier`，模型只输出正文与 DOI，作者/年份/期刊/**PDF 页码**由查库后确定性生成；批量反查剔除幻觉 DOI、聚合页级证据写入 BibTeX `pages` 与 Markdown `PDF p.N`，SSE 流末追加核验块。将「引用可追溯」从提示词约束升级为工程约束，模型无法编造页码。
- **结构化写作产物**：草稿服务以 `{section, text, doiRefs}` 契约输出段落 + 已核验引用卡片 + 页级证据 + 一键导出的 BibTeX/Markdown；设计 `NO_SOURCE` / `LLM_UNAVAILABLE` / `EMPTY_TOPIC` 三态降级，无可靠来源时不生成内容，并用信号量控制并发。
- **写法启发层**：定义 7 类修辞功能（gap / contribution / method / comparison / result / limitation / hedging），规则打标写入页块 metadata 并下推到 SQL 过滤；引入 `moves_version` 使规则迭代可**安全重放回填**，3413 个存量页块只改 metadata、**零向量重算**；表达句式全部取自真实 PDF 原文并做 DOI 多样化，附 DOI 与页码可回原文核对。
- **云端数据工程与可靠性**：因 CloudBase 个人版 PG 无 TCP/JDBC，自研 HTTP 数据通道（PostgREST 写入 + 参数化 `exec-pgsql`）、Spring AI `VectorStore` 与 `ChatMemoryRepository` 实现，会话记忆跨容器重启不丢；按 `kind` 建 partial HNSW 隔离不同业务向量；外部 API 统一超时上限、429 不重试放大、故障切源与可读降级。
- **Zotero 增量同步与离线 ETL**：基于 Web API v3 `since` 版本检查点落 PG，实现幂等 upsert（覆盖新增/变更、删除只上报）、**失败不推进版本下轮自动重放**；首次同步 71 条 → 69 篇、版本 0→3597。另以 Zotero SQLite 只读导出 + PyMuPDF 页级切片构建 67 篇 / 883 页 / 3413 页块的全文索引。

**项目结果**：线上全链路可用（前端 4 个路由 + SSE 对话 + 草稿/写法面板）；文献主档 69 篇、页块 3413 个全部带修辞标签；82 个离线单测通过；写接口鉴权、密钥环境变量注入、SPA fallback、灰度发布等工程链路完整。

---

## 面试可展开的技术判断

| 问题 | 回答要点 |
|---|---|
| 为什么 RAG 不用 `QuestionAnswerAdvisor`？ | 它只接一个 VectorStore、单次召回、固定模板，无法分级过滤和下推 metadata；自研 VectorStore 未实现 `filterExpression`，挂上会混召回其他业务向量；它注入的是不带 DOI/页码的纯文本，等于在引用核验链旁开旁路。因此改为显式服务编排，Advisor 链只保留会话记忆。 |
| 为什么用 `@Tool` 直连 HTTP 而不部署 MCP Server？ | 云端常驻服务多一个故障点（CloudRun 会缩容到 0），公开文献检索是确定性查询，交给模型决定是否调用反而降低可靠性；MCP 只在需要多异构源让模型自主选源、或把工具暴露给外部 Agent 时才值得。 |
| 页码为什么不让模型写？ | 模型曾编造不存在的 PDF 页码。改为由页级证据表聚合 `pageHints`，服务端生成 BibTeX/Markdown，模型只给 DOI，从架构上消除该类幻觉。 |
| 为什么放弃 Web of Science？ | 条款禁止与 AI 结合且 Starter 无摘要，合规与数据收益不匹配，改用 OpenAlex + Crossref 并明确「公开候选不入库」。 |
| 多用户 / 增量维护怎么演进？ | 当前单用户；多用户需引入 `owner_id` 隔离、BibTeX/RIS 元数据一次导入 + PDF 分片上传与对象存储、`etl_jobs` 持久化、配额与 owner 分区索引；Zotero 侧已具备 `since` 检查点，容器缩容到 0 时可用外部定时触发同步接口补齐。 |

---

## 精简版（简历空间有限时用）

**云端 AI 论文写作助手**　Java 21 / Spring Boot / Spring AI / DashScope / CloudBase(PG+pgvector) / Vue 3 / Zotero API

独立设计并上线 Agent 化论文写作系统：以 `AppProfile` 声明式装配只读工具集与会话记忆，实现「文献级 → PDF 页块级 → 修辞功能级」三级级联检索；由服务端反查 DOI、剔除幻觉引用并依据页级证据确定性生成 PDF 页码与 BibTeX/Markdown 导出，产出可核验的结构化章节草稿；自建 HTTP 向量通道与 PG 会话记忆解决云端无 JDBC 限制，Zotero `since` 检查点实现失败可重放的幂等增量同步。69 篇文献 / 3413 页块 / 82 个单测，前端已公开部署。
