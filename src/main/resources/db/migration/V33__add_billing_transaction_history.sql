-- 결제 내역에 보일 주문 이름과 토스 영수증 주소, 테스트 키로 처리한 결제인지 둔다
-- 지금까지는 라이브 키로 결제한 적이 없어 기존 기록은 테스트로 둔다. 새 기록은 서버가 쓰는 키를 보고 넣고 기본값은 두지 않는다
ALTER TABLE billing_transactions
    ADD COLUMN order_name VARCHAR(100) NULL,
    ADD COLUMN receipt_url VARCHAR(512) NULL,
    ADD COLUMN test_mode BOOLEAN NOT NULL DEFAULT TRUE;

ALTER TABLE billing_transactions ALTER COLUMN test_mode DROP DEFAULT;

UPDATE billing_transactions t JOIN checkout_sessions c ON c.id = t.checkout_session_id
SET t.order_name = c.order_name;

UPDATE billing_transactions t JOIN subscriptions s ON s.id = t.subscription_id
SET t.order_name = CONCAT('TeampleSpace ', s.plan_key, ' 요금제 1개월')
WHERE t.checkout_session_id IS NULL;
