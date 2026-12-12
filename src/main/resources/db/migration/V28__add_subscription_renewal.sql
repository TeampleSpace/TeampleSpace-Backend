-- 정기 결제. 결제일은 처음 시작한 시각 billing_anchor에서 period_index달 뒤로 계산해 밀리지 않는다
-- next_charge_at은 다음 결제 시도 시각이고 결제 기록을 만들면 비운다. retry_count는 이번 기간에 실패한 결제 수다
ALTER TABLE subscriptions
    ADD COLUMN billing_anchor DATETIME(6) NULL,
    ADD COLUMN period_index INT NOT NULL DEFAULT 0,
    ADD COLUMN retry_count INT NOT NULL DEFAULT 0,
    ADD COLUMN next_charge_at DATETIME(6) NULL,
    ADD COLUMN ended_reason VARCHAR(16) NULL,
    ADD COLUMN ended_at DATETIME(6) NULL,
    ADD KEY subscriptions_charge_idx (status, next_charge_at),
    ADD CONSTRAINT subscriptions_ended_reason_check CHECK (ended_reason IN ('payment_failed', 'canceled', 'refunded'));

-- 해지를 예약한 구독도 기간 끝에 작업기가 끝내도록 다음 결제 시각을 둔다
UPDATE subscriptions
SET billing_anchor = current_period_start,
    next_charge_at = IF(status IN ('active', 'past_due'), current_period_end, NULL);

ALTER TABLE subscriptions MODIFY billing_anchor DATETIME(6) NOT NULL;

-- 정기 결제는 승인 전에 pending 기록을 먼저 만들고 작업기가 임대해 승인한다
ALTER TABLE billing_transactions
    DROP CHECK billing_transactions_state_check,
    ADD CONSTRAINT billing_transactions_state_check
        CHECK (state IN ('pending', 'done', 'failed', 'canceled', 'partial_canceled')),
    ADD COLUMN attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at DATETIME(6) NULL,
    ADD COLUMN lease_token BINARY(16) NULL,
    ADD COLUMN lease_expires_at DATETIME(6) NULL,
    ADD KEY billing_transactions_work_idx (state, next_attempt_at);
