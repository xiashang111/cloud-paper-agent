CREATE INDEX IF NOT EXISTS vector_store_paper_hnsw ON public.vector_store USING hnsw (embedding vector_cosine_ops) WHERE (metadata->>'kind') = 'paper'
CREATE INDEX IF NOT EXISTS vector_store_page_hnsw ON public.vector_store USING hnsw (embedding vector_cosine_ops) WHERE (metadata->>'kind') = 'paper_page'
CREATE INDEX IF NOT EXISTS vector_store_kind_btree ON public.vector_store ((metadata->>'kind'))
