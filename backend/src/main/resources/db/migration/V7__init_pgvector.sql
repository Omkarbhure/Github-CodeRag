-- Flyway migration: V7__init_pgvector.sql
-- Store 768-dim Gemini embeddings directly in PostgreSQL using pgvector (replaces Qdrant)

CREATE EXTENSION IF NOT EXISTS vector;

ALTER TABLE code_chunks
    ADD COLUMN IF NOT EXISTS embedding vector(768);

CREATE INDEX IF NOT EXISTS idx_code_chunks_embedding_hnsw
    ON code_chunks USING hnsw (embedding vector_cosine_ops);
