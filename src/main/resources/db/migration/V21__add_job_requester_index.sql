-- 내 사용량을 기간별로 센다
CREATE INDEX jobs_requester_created_idx ON jobs (requester_id, created_at);
