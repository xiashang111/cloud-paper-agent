CREATE TABLE IF NOT EXISTS public.zotero_sync_state (id text PRIMARY KEY, library_version bigint NOT NULL DEFAULT 0, last_sync_at timestamptz NOT NULL DEFAULT now(), last_result text, created_at timestamptz NOT NULL DEFAULT now())
GRANT USAGE ON SCHEMA public TO authenticated, service_role, anon, cloudbase_read_only_user_postgres_hu9lork4
GRANT SELECT, INSERT, UPDATE ON public.zotero_sync_state TO authenticated, service_role
GRANT SELECT ON public.zotero_sync_state TO anon, cloudbase_read_only_user_postgres_hu9lork4
INSERT INTO public.zotero_sync_state (id, library_version, last_result) VALUES ('zotero', 0, 'initialized') ON CONFLICT (id) DO NOTHING
