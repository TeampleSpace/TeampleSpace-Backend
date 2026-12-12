-- 팀원 확인 표시는 확인한 개정에 묶는다. 개정이 바뀌면 확인 전으로 본다
ALTER TABLE materials
    ADD COLUMN verified_revision_id BINARY(16) NULL,
    ADD COLUMN verified_by BINARY(16) NULL,
    ADD COLUMN verified_at DATETIME(6) NULL,
    ADD CONSTRAINT materials_verified_by_fk FOREIGN KEY (verified_by) REFERENCES users (id);
