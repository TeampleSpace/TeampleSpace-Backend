-- 댓글이 가리키는 자료 글의 위치와 해결 처리. 기존 댓글은 위치 없이 해결되지 않은 그대로 둔다
ALTER TABLE material_comments
    ADD COLUMN anchor JSON NULL,
    ADD COLUMN resolved_at DATETIME(6) NULL,
    ADD COLUMN resolved_by BINARY(16) NULL,
    ADD CONSTRAINT material_comments_resolver_fk FOREIGN KEY (resolved_by) REFERENCES users (id),
    ADD CONSTRAINT material_comments_resolved_check CHECK ((resolved_at IS NULL) = (resolved_by IS NULL));
