-- 구독 환불. 취소할 결제마다 같은 주문 번호의 refund 기록 하나를 두어 같은 결제를 두 번 환불하지 않는다
ALTER TABLE billing_transactions
    DROP CHECK billing_transactions_kind_check,
    ADD CONSTRAINT billing_transactions_kind_check CHECK (kind IN ('charge', 'refund'));
