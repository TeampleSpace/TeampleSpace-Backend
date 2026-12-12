-- 토스에서 지울 빌링키. 결제 수단 변경과 회원 탈퇴가 쓴다. 실패하면 다시 시도하고 끝나면 빌링키를 비운다
-- 탈퇴 뒤에도 지울 수 있게 사용자와 카드 정보에 외래 키를 두지 않는다
CREATE TABLE billing_key_deletions (
    id BINARY(16) NOT NULL,
    user_id BINARY(16) NOT NULL,
    billing_key_ciphertext VARBINARY(512) NULL,
    billing_key_iv BINARY(12) NULL,
    billing_key_hash BINARY(32) NOT NULL,
    state VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL,
    lease_token BINARY(16) NULL,
    lease_expires_at DATETIME(6) NULL,
    failure_code VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY billing_key_deletions_due_idx (state, next_attempt_at),
    KEY billing_key_deletions_hash_idx (billing_key_hash),
    CONSTRAINT billing_key_deletions_state_check CHECK (state IN ('pending', 'done', 'failed'))
) ENGINE = InnoDB;
