-- 발표 대본은 슬라이드마다 마지막으로 만든 키워드와 전환 멘트만 둔다. 만들 때 본 글의 해시로 오래됨을 판단한다
CREATE TABLE slide_scripts (
    slide_id BINARY(16) NOT NULL,
    project_id BINARY(16) NOT NULL,
    presentation_id BINARY(16) NOT NULL,
    generation BIGINT UNSIGNED NOT NULL,
    keywords JSON NOT NULL,
    transition_text VARCHAR(200) NULL,
    content_hash BINARY(32) NOT NULL,
    job_id BINARY(16) NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (slide_id),
    KEY slide_scripts_presentation_idx (presentation_id),
    CONSTRAINT slide_scripts_slide_fk FOREIGN KEY (project_id, slide_id) REFERENCES slides (project_id, id)
) ENGINE = InnoDB;
