-- 자료를 어떻게 만들었는지 구분한다. research는 AI 자료 조사 결과를 저장한 메모다
ALTER TABLE materials ADD COLUMN created_from VARCHAR(16) NOT NULL DEFAULT 'direct' AFTER kind,
    ADD CONSTRAINT materials_created_from_check CHECK (created_from IN ('direct', 'research'));
