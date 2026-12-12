-- 작업 한 건이 AI 제공자에 쓴 양. 운영자가 유형별 원가를 집계할 때 쓰고 작업 응답에는 넣지 않는다
ALTER TABLE jobs
    ADD COLUMN ai_calls INT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN ai_input_tokens BIGINT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN ai_output_tokens BIGINT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN ai_web_searches INT UNSIGNED NOT NULL DEFAULT 0;
