-- 만료 기록 정리가 지울 행을 범위로 찾도록 만료와 보관 기준 시각에 인덱스를 둔다
CREATE INDEX auth_session_expiry_idx ON auth_sessions (expires_at);
CREATE INDEX auth_challenge_expiry_idx ON auth_challenges (expires_at);
CREATE INDEX auth_transaction_expiry_idx ON auth_transactions (expires_at);
CREATE INDEX idempotency_records_expiry_idx ON idempotency_records (expires_at);
CREATE INDEX auth_rate_limit_window_idx ON auth_rate_limits (window_started_at);
CREATE INDEX project_events_created_idx ON project_events (created_at);
