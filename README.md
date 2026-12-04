# 云端 AI 论文写作助手 · Cloud Paper Agent

> 一个面向研究生论文写作场景的 **Agent 化写作辅助系统**：从自己的 Zotero 文献库出发，把「找文献 → 定位原文证据 → 组织论证 → 生成可核验引用的章节草稿」做成一条可追溯的流水线，而不是一个聊天框或一次向量召回。

在线体验：<https://puny-sole-d8grjs79ka02089ab-1531384882.tcloudbaseapp.com/paper-assistant>

简历版项目描述见 [RESUME.md](./RESUME.md)。

---

## 它解决什么问题

普通 RAG 问答给的是「一段答案」，而写论文真正需要的是三件事：

1. **这句话该挂哪篇文献** —— 引用必须能反查，不能让模型编 DOI；
2. **这个细节在原文第几页** —— 摘要里没有实验参数，必须回到 PDF 全文；
3. **这一节的论证怎么组织** —— 需要看到同类论文在「指出研究空白 / 声明贡献 / 描述局限」时是怎么落笔的。

本项目围绕这三点，把输出设计成**结构化写作产物**：段落正文 + 已核验引用卡片 + 页级原文证据 + 可导出的 BibTeX / Markdown，而不是自由文本。

---

## 架构

```mermaid
flowchart TB
    U[用户: 写作模块 + 主题 / 问题] --> C[Vue 3 前端<br/>SSE 流式对话 · 草稿面板 · 写法启发面板]

    C -->|HTTP / SSE| B[Spring Boot 3 后端<br/>CloudRun 容器]

    subgraph Agent[Agent 编排层]
        P[AppProfile 声明式装配<br/>提示词 / 工具集 / 记忆 / 核验开关]
        T[Tool Calling 只读工具集<br/>searchLibrary · readPaperDetail<br/>searchPaperPages · readPaperPage<br/>discoverPapers · suggestWritingPatterns]
        M[MessageChatMemoryAdvisor<br/>PgChatMemoryRepository 跨重启记忆]
        P --> T
        P --> M
    end

    B --> Agent

    subgraph Retrieval[三级级联检索 CascadeRetriever]
        L1[L1 文献级<br/>标题 / 摘要 / 关键词向量筛查]
        L2[L2 页块级<br/>写作模块 + 修辞功能过滤<br/>返回 DOI + PDF 物理页码]
        L3[L3 修辞功能级<br/>从真实原文抽句式]
        L1 -.只重排不硬过滤.-> L2 --> L3
    end

    Agent --> Retrieval

    subgraph Data[云端数据层 · CloudBase PostgreSQL]
        PAP[(papers 主档<br/>69 篇)]
        VEC[(vector_store<br/>摘要向量 + 3413 页块<br/>partial HNSW)]
        MEM[(chat_messages)]
        STATE[(zotero_sync_state<br/>版本检查点)]
    end

    Retrieval --> Data

    B --> V[CitationVerifier<br/>DOI 反查 · 剔除幻觉 · 页码聚合]
    V --> O[结构化草稿<br/>paragraphs / citations / bibtex / markdown]

    Z[Zotero Web API v3<br/>since 增量] --> S[ZoteroSyncService<br/>幂等 upsert · 失败不推进版本]
    S --> Data
    E[离线 ETL<br/>Zotero SQLite → PyMuPDF 页级切片] --> Data
    W[OpenAlex / Crossref<br/>公开候选] -.仅查询, 不入库.-> Agent
```

**关键取舍**：检索是显式的服务编排（`CascadeRetriever`），**没有**挂 `QuestionAnswerAdvisor`。原因见 [技术决策](#技术决策) —— 分级过滤、元数据下推、引用可信链这三点，Advisor 的单次召回都做不到。

---

## 核心能力

### 1. 声明式 Agent 装配与信任边界

`AppProfile` 把提示词、工具集、记忆窗口、核验开关收敛成一份可枚举的配置（`GET /api/ai/app/profiles`），`AppProfileRuntime.build(...)` 统一装配 ChatClient。工具集**全部只读**：写库、灌页块、增量同步都走带 `X-Admin-Token` 的管理接口，模型没有写权限 —— 这是为了防止模型擅自把公开检索到的 DOI 写进自建文献库（实际发生过，已在设计上封死）。

提示词里写明了决策边界：

| 场景 | 走哪条路 |
|---|---|
| 写某个章节、找自己读过的文献、查原文页码 | 自建云端文献库 |
| 库内缺料、想了解公开研究现状 | `discoverPapers`（OpenAlex → Crossref 降级），**候选不入库** |
| 概念解释、语言润色 | 直接回答，不触发检索 |

### 2. 三级级联检索

- **L1 文献级**：把标题、摘要、关键词拼成 embedding 文本，向量筛出相关文献；
- **L2 页块级**：PDF 按页切片入库，按 `module`（intro / related_work / method / experiment / discussion）+ `move`（修辞功能）+ 向量相似度检索，返回 **DOI + PDF 物理页码 + 原文片段**；
- **L3 修辞功能级**：从命中的原文里抽含信号词的句子，聚合成「同模块 + 同修辞动作」的表达卡片。

L1 的 DOI 集合只用于**重排**，不做硬过滤：模块标签是规则推断的，硬过滤会因一级漏判误杀证据。全程 2 次 embedding，草稿的 `note` 会回传检索轨迹（命中几篇、几条页级证据、其中几条来自一级筛中文献），便于审计。

### 3. 引用可信性由服务端保证

模型只负责写段落正文和它引用的 DOI。作者、年份、期刊、**PDF 页码**全部由 `CitationVerifier` 查库后确定性生成：

- 归一化并反查 DOI，库里不存在的直接剔除（`rejectedDois`）；
- 聚合页级证据得到 `pageHints`，写进 BibTeX 的 `pages = {…}` 和 Markdown 的 `PDF p. N`；
- SSE 流末追加 `[[CITATION_AUDIT]]` 核验块，前端独立渲染。

因此模型无法"编造第 9394 页"这类幻觉页码 —— 页码根本不由它输出。

### 4. 写法层：从「引用什么」到「怎么表达」

`WritingMove` 定义 7 类修辞动作（gap / contribution / method / comparison / result / limitation / hedging），按信号短语给每个页块打 `moves` 标签，并写入 `moves_version`。规则迭代后只需递增版本号，回填接口会**只重算版本不一致的页块**，可安全重放；回填只改 `metadata`，**不重算 embedding**（3413 个页块零向量重算）。

`WritingPatternService` 输出的句式**全部来自真实 PDF 原文**，带 DOI 和物理页码，并做 DOI 多样化，避免同一篇论文刷屏；它不是模型生成的范文。

### 5. 结构化产物与降级

`WritingDraftService` 输出 `{section, text, doiRefs}` 契约，组装成 `DraftResult(status, module, topic, paragraphs, citations, bibtex, markdown, rejectedDois, ...)`。三态降级 `NO_SOURCE` / `LLM_UNAVAILABLE` / `EMPTY_TOPIC` 保证"没有可核验资料就不编"，草稿接口用 `Semaphore(3)` 做并发闸门。

### 6. Zotero 增量同步

Zotero Web API v3 的 `since=<libraryVersion>` + `Last-Modified-Version` 检查点落 PG，幂等 upsert 覆盖新增/变更，删除条目只上报不物理删；**任何一步失败都不推进版本**，下轮自动重放。首次同步拉取 71 条、upsert 69 篇、版本 `0 → 3597`；后续无变更返回 `NO_CHANGE`。

### 7. 完全云端的数据通道

CloudBase 个人版 PostgreSQL 不提供 TCP/JDBC，因此没有用现成 starter，而是自研了基于 HTTP 的数据层：

- `CloudBaseRdbClient`：PostgREST 写入 + `/v1/rdb/exec-pgsql` 参数化只读 SQL；
- `CloudBaseHttpVectorStore`：实现 Spring AI `VectorStore` 接口，`$1::vector` 参数化相似度查询；
- `PgChatMemoryRepository`：实现 `ChatMemoryRepository`，对齐 `saveAll` 全量窗口语义，会话记忆跨容器重启不丢；
- `kind = 'paper' | 'paper_page'` 分两类建 **partial HNSW** 索引，避免与恋爱语料互相污染。

外部 API 统一 6–8s 超时、429 不重试放大、异常降级返回可读文本，不会因为一次公开检索失败拖垮整轮对话。

---

## 技术决策

| 决策 | 为什么 |
|---|---|
| 不用 `QuestionAnswerAdvisor` | 只接一个 VectorStore、单次检索、固定模板，做不了分级；自研 VectorStore 未实现 `filterExpression`，挂上会混召回不同业务的向量；且它注入的纯文本不带 DOI/页码，绕开了引用核验链 |
| 用 `@Tool` 直连 HTTP，不单独部署 MCP Server | 云端常驻服务多一个故障点，CloudRun 会缩容到 0；检索是确定性查询，交给模型决定是否调工具反而降低可靠性 |
| 不上 Web of Science | 条款禁止与 AI 结合、Starter 套餐不返回摘要，合规风险高于收益；改用 OpenAlex + Crossref |
| Zotero 走 Web API v3 而非 MCP | stdio 型依赖本地客户端，与「完全云端」冲突；增量能力本就来自 `since`，MCP 只是包一层 |
| 公开候选不入库 | 明确区分「我的文献库」与「网上查到的」，避免污染引用可信性 |
| 页码由服务端生成 | 模型编页码不可控；数据库证据是唯一事实来源 |

---

## 技术栈

| 层 | 技术 |
|---|---|
| 后端 | Java 21、Spring Boot 3.4.4、Spring AI 1.0.0、Spring AI Alibaba 1.0.0.2、Reactor / SSE、Tool Calling、Jackson |
| 模型 | DashScope `qwen-plus`、`text-embedding-v2`（1536 维） |
| 数据与云 | 腾讯云 CloudBase（CloudRun / PostgreSQL + pgvector 0.8.2 / 静态托管）、PostgREST、HNSW |
| 前端 | Vue 3、Vite、Element Plus、EventSource |
| 数据工程 | Zotero Web API v3、Zotero SQLite 只读导出、PyMuPDF、Python 离线 ETL |
| 公开文献源 | OpenAlex、Crossref |
| 测试 | JUnit 5，82 个离线单元测试 |

---

## 数据规模

- 自建文献主档 **69 篇**，摘要向量 69 条
- PDF 全文页块 **3413 个**（67 篇 / 883 页），全部带 `moves` 标签
- `chat_messages` 持久化会话记忆，`zotero_sync_state` 持久化增量检查点
- 前端 SPA 4 个路由全部支持刷新直达（构建期生成 fallback）

---

## 目录结构

```
src/main/java/com/yupi/yuaiagent/
├── app/          AppProfile 声明式装配、PaperApp 对话入口
├── config/       CloudBase / Zotero / CORS / 提示词配置
├── controller/   对话、草稿、写法启发、文献库、Zotero 同步接口
├── paper/        文献主档、页块、级联检索、写作模块、修辞功能、引用核验、草稿与表达模式
├── rag/          HTTP 数据通道、自研 VectorStore、PG 会话记忆
├── tools/        @Tool 只读工具集（含公开文献检索）
└── zotero/       Web API 客户端、条目映射、检查点、增量同步服务

deploy-cloudrun/  云托管 Dockerfile、建表 DDL、部署配置
scripts/          Zotero 导出、PDF 页级切片、幂等灌库、move 回填、Key 校验
yu-ai-agent-frontend/  Vue 3 前端
```

---

## 本地运行

**前置**：JDK 21、Node 18+、一个 CloudBase 环境（PostgreSQL + 静态托管）、DashScope API Key。

```bash
# 1. 配置环境变量（.env 为 Java properties 格式，注释必须单独一行）
cp .env.example .env

# 2. 建表：按顺序执行 deploy-cloudrun/*_statements.sql

# 3. 后端
./mvnw spring-boot:run -Dspring-boot.run.profiles=cloudbase

# 4. 前端
cd yu-ai-agent-frontend
npm install
# 新建 .env.production 指向你的后端 /api 地址
npm run dev
```

关键环境变量（真实值只放 `.env` / 容器环境变量，**不要提交**）：

| 变量 | 用途 |
|---|---|
| `DASHSCOPE_API_KEY` | 百炼 chat / embedding |
| `CLOUDBASE_API_KEY` | PG HTTP 通道（PostgREST + exec-pgsql） |
| `PAPER_ADMIN_TOKEN` | 写接口鉴权 |
| `ZOTERO_USER_ID` / `ZOTERO_API_KEY` | 增量同步（只读 Key，不选写权限） |

> 注意：`.env` 是 Java properties 格式，**行内中文注释会被并进变量值**，历史上曾因此导致 401。注释请单独一行。

---

## 数据与合规

- 自建库只存个人 Zotero 元数据与自建 PDF 页块；公开检索结果仅作为候选展示，不写入库；
- 未接入 Web of Science：其条款禁止与 AI 结合，且套餐不返回摘要；
- 仓库不含任何 API Key、`.env`、PDF 原文、Zotero 导出数据或构建产物；
- Zotero Web API 只能看到已同步到 zotero.org 的条目，PDF 附件全文仍由本地 ETL 处理。

---

## 开源说明

本项目**基于 [liyupi/yu-ai-agent](https://github.com/liyupi/yu-ai-agent) 教程骨架二次开发**，保留了 Spring Boot 工程结构与部分通用工具（PDF 生成、网页抓取等）；论文写作助手的业务模型、Agent 编排、云端数据层、三级检索、引用核验、写法层、Zotero 增量同步与前端页面均为重新设计与实现。

仓库中 `yu-image-search-mcp-server/` 为教程自带的示例子模块，与论文助手主链路无关，仅作参考保留。
