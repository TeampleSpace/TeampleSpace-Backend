-- 서명을 확인한 토스페이먼츠 웹훅. 본문은 두지 않고 처리에 필요한 값만 둔다. 빌링키는 해시만 둔다
CREATE TABLE billing_webhook_inbox (
    id BINARY(16) NOT NULL,
    provider VARCHAR(16) NOT NULL,
    event_key BINARY(32) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    payment_key VARCHAR(200) NULL,
    billing_key_hash BINARY(32) NULL,
    state VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL,
    error_code VARCHAR(64) NULL,
    received_at DATETIME(6) NOT NULL,
    processed_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY billing_webhook_inbox_event_uk (provider, event_key),
    KEY billing_webhook_inbox_work_idx (state, next_attempt_at),
    CONSTRAINT billing_webhook_inbox_provider_check CHECK (provider IN ('toss')),
    CONSTRAINT billing_webhook_inbox_state_check CHECK (state IN ('received', 'processed', 'ignored', 'failed'))
) ENGINE = InnoDB;

-- 결제 상태 변경 웹훅은 결제 키로 거래를 찾는다
ALTER TABLE billing_transactions ADD KEY billing_transactions_payment_key_idx (provider, payment_key);
