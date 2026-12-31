-- Flyway migration: V9__init_rate_limits_and_quota.sql
-- Persistent Postgres-backed rate limits (with expiry) and atomic daily Gemini quota tracking.

CREATE TABLE IF NOT EXISTS rate_limit_buckets (
    bucket_key VARCHAR(255) PRIMARY KEY,
    window_start TIMESTAMP WITH TIME ZONE NOT NULL,
    request_count INT NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rate_limit_buckets_expires_at
    ON rate_limit_buckets(expires_at);

CREATE TABLE IF NOT EXISTS gemini_daily_quota (
    quota_date DATE PRIMARY KEY,
    call_count BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Prevent duplicate (owner_id, full_name) rows under concurrent imports (keep latest if duplicates exist).
DELETE FROM github_repositories a
USING github_repositories b
WHERE a.owner_id = b.owner_id
  AND a.full_name = b.full_name
  AND a.created_at < b.created_at;

CREATE UNIQUE INDEX IF NOT EXISTS uq_github_repositories_owner_fullname
    ON github_repositories(owner_id, full_name);
