-- Flyway migration: V8__add_repository_file_content.sql
-- Persist source file text in PostgreSQL so /files/content survives ephemeral container restarts.

ALTER TABLE repository_files
    ADD COLUMN IF NOT EXISTS content TEXT,
    ADD COLUMN IF NOT EXISTS content_size_bytes BIGINT NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS idx_repository_files_repo_path
    ON repository_files(repository_id, file_path);
