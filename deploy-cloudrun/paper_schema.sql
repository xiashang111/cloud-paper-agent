-- 完全云端 AI 论文助手 · 数据库结构
-- 环境：CloudBase 个人版 PostgreSQL（pgvector 0.8.2）
-- 执行：tcb db execute -e puny-sole-d8grjs79ka02089ab --sql "$(cat deploy-cloudrun/paper_schema.sql)"
--
-- 通道约定：
--   写入 / 删除：PostgREST /v1/rdb/rest/<table>（以 authenticated / service_role 身份）
--   复杂查询：   /v1/rdb/exec-pgsql（只读角色，参数化 SQL）
-- 因此每张新表都必须显式授权给 authenticated、service_role、只读角色。

-- ============ 1) 文献主档 ============
CREATE TABLE IF NOT EXISTS public.papers (
    id            uuid PRIMARY KEY,
    doi           text UNIQUE,                       -- 幂等去重键；无 DOI 的文献用本地键 zotero:<key>
    title         text NOT NULL,
    authors       jsonb       NOT NULL DEFAULT '[]'::jsonb,
    year          integer,
    venue         text,
    abstract      text,
    modules       text[]      NOT NULL DEFAULT '{}'::text[],  -- 写作模块标签，可多值
    topics        text[]      NOT NULL DEFAULT '{}'::text[],  -- Zotero 分类/标签，保留原始信息
    source        text        NOT NULL DEFAULT 'zotero',
    zotero_key    text,
    item_type     text,
    url           text,
    oa_pdf_url    text,
    citation_key  text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS papers_modules_idx ON public.papers USING GIN (modules);
CREATE INDEX IF NOT EXISTS papers_year_idx    ON public.papers (year);
CREATE INDEX IF NOT EXISTS papers_doi_idx     ON public.papers (doi);

COMMENT ON TABLE public.papers IS '论文助手文献主档；modules 用于按写作模块收窄检索候选集';
COMMENT ON COLUMN public.papers.modules IS '写作模块：intro / related_work / method / experiment / discussion / general';

-- ============ 2) 会话记忆（云端持久化） ============
-- 对应 Spring AI ChatMemoryRepository：按 conversationId 存整段消息窗口。
CREATE TABLE IF NOT EXISTS public.chat_messages (
    id               bigserial PRIMARY KEY,
    conversation_id  text NOT NULL,
    app              text NOT NULL DEFAULT 'paper',   -- 应用隔离：paper / love / manus
    message_type     text NOT NULL,                   -- USER / ASSISTANT / SYSTEM / TOOL
    content          text NOT NULL,
    seq              integer NOT NULL,                -- 同一会话内的顺序
    created_at       timestamptz NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX IF NOT EXISTS chat_messages_conv_seq_idx
    ON public.chat_messages (conversation_id, app, seq);
CREATE INDEX IF NOT EXISTS chat_messages_conv_idx
    ON public.chat_messages (conversation_id, app, created_at);

COMMENT ON TABLE public.chat_messages IS '云端持久化的多轮对话记忆，替代容器内存 ChatMemory';

-- ============ 3) 灌库审计 ============
CREATE TABLE IF NOT EXISTS public.import_log (
    id          bigserial PRIMARY KEY,
    batch_id    uuid NOT NULL,
    source      text,
    total       integer NOT NULL DEFAULT 0,
    inserted    integer NOT NULL DEFAULT 0,
    skipped     integer NOT NULL DEFAULT 0,
    status      text NOT NULL DEFAULT 'running',   -- running / success / failed
    error       text,
    created_at  timestamptz NOT NULL DEFAULT now()
);

COMMENT ON TABLE public.import_log IS '文献导入批次审计，失败可重放';

-- ============ 4) 授权（与 vector_store 保持一致） ============
-- PostgREST 写入走 authenticated / service_role；exec-pgsql 查询走只读角色。
GRANT USAGE ON SCHEMA public TO authenticated, service_role, anon,
    cloudbase_read_only_user_postgres_hu9lork4;

GRANT SELECT, INSERT, UPDATE, DELETE ON public.papers,
    public.chat_messages, public.import_log TO authenticated, service_role;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO authenticated, service_role;
GRANT SELECT ON public.papers, public.chat_messages, public.import_log
    TO anon, cloudbase_read_only_user_postgres_hu9lork4;
