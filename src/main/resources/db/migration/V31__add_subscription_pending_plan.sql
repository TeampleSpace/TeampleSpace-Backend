-- 다음 결제일부터 적용할 하위 요금제. 금액은 예약할 때 값으로 고정한다
ALTER TABLE subscriptions
    ADD COLUMN pending_plan_key VARCHAR(32) NULL,
    ADD COLUMN pending_plan_version VARCHAR(64) NULL,
    ADD COLUMN pending_amount_minor BIGINT NULL;
