-- Zotero Web API v3 增量同步：版本检查点表（可选增强）
--
-- 作用：持久化 since=<libraryVersion>，容器重启后不必全量重拉。
-- 未执行本脚本也能同步：ZoteroSyncStateStore 会自动降级为内存检查点，
-- 靠 DOI 幂等 upsert 保证重启后重拉全量不会产生重复数据。
--
-- 执行方式（与 paper_schema_statements.sql 一致，逐条执行）：
--   tcb db execute --file deploy-cloudrun/zotero_sync_schema_statements.sql
--
-- 注意：CloudBase 个人版 PG 是共享集群，DDL 后必须显式 GRANT，
-- 否则 /v1/rdb/rest 用 service_role 访问会返回 42501。

CREATE TABLE IF NOT EXISTS public.zotero_sync_state (
    id text PRIMARY KEY,
    library_version bigint NOT NULL DEFAULT 0,
    last_sync_at timestamptz NOT NULL DEFAULT now(),
    last_result text,
    created_at timestamptz NOT NULL DEFAULT now()
);

GRANT USAGE ON SCHEMA public TO authenticated, service_role, anon, cloudbase_read_only_user_postgres_hu9lork4;
GRANT SELECT, INSERT, UPDATE ON public.zotero_sync_state TO authenticated, service_role;
GRANT SELECT ON public.zotero_sync_state TO anon, cloudbase_read_only_user_postgres_hu9lork4;

-- 初始化一行检查点（since=0 表示首轮全量；之后由服务端 upsert 推进）
INSERT INTO public.zotero_sync_state (id, library_version, last_result)
VALUES ('zotero', 0, 'initialized')
ON CONFLICT (id) DO NOTHING;
