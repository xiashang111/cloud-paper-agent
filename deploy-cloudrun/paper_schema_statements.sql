CREATE TABLE IF NOT EXISTS public.papers (id uuid PRIMARY KEY, doi text UNIQUE, title text NOT NULL, authors jsonb NOT NULL DEFAULT '[]'::jsonb, year integer, venue text, abstract text, modules text[] NOT NULL DEFAULT '{}'::text[], topics text[] NOT NULL DEFAULT '{}'::text[], source text NOT NULL DEFAULT 'zotero', zotero_key text, item_type text, url text, oa_pdf_url text, citation_key text, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now())
CREATE INDEX IF NOT EXISTS papers_modules_idx ON public.papers USING GIN (modules)
CREATE INDEX IF NOT EXISTS papers_year_idx ON public.papers (year)
CREATE INDEX IF NOT EXISTS papers_doi_idx ON public.papers (doi)
CREATE TABLE IF NOT EXISTS public.chat_messages (id bigserial PRIMARY KEY, conversation_id text NOT NULL, app text NOT NULL DEFAULT 'paper', message_type text NOT NULL, content text NOT NULL, seq integer NOT NULL, created_at timestamptz NOT NULL DEFAULT now())
CREATE UNIQUE INDEX IF NOT EXISTS chat_messages_conv_seq_idx ON public.chat_messages (conversation_id, app, seq)
CREATE INDEX IF NOT EXISTS chat_messages_conv_idx ON public.chat_messages (conversation_id, app, created_at)
CREATE TABLE IF NOT EXISTS public.import_log (id bigserial PRIMARY KEY, batch_id uuid NOT NULL, source text, total integer NOT NULL DEFAULT 0, inserted integer NOT NULL DEFAULT 0, skipped integer NOT NULL DEFAULT 0, status text NOT NULL DEFAULT 'running', error text, created_at timestamptz NOT NULL DEFAULT now())
GRANT USAGE ON SCHEMA public TO authenticated, service_role, anon, cloudbase_read_only_user_postgres_hu9lork4
GRANT SELECT, INSERT, UPDATE, DELETE ON public.papers, public.chat_messages, public.import_log TO authenticated, service_role
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO authenticated, service_role
GRANT SELECT ON public.papers, public.chat_messages, public.import_log TO anon, cloudbase_read_only_user_postgres_hu9lork4
