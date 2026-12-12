-- 결제 수단을 바꾼 뒤 이전 빌링키를 토스에서 지운다. 실패하면 다시 시도하고 끝나면 빌링키를 비운다
CREATE TABLE billing_key_deletions (
    id BINARY(16) NOT NULL,
    customer_id BINARY(16) NOT NULL,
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
    CONSTRAINT billing_key_deletions_customer_fk FOREIGN KEY (customer_id) REFERENCES billing_customers (id),
    CONSTRAINT billing_key_deletions_state_check CHECK (state IN ('pending', 'done', 'failed'))
) ENGINE = InnoDB;
