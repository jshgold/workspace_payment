-- phase-05 5-4 6단계: 입금 대사 대상 조회용 인덱스. (intent.md 5절 "입금 대사")
-- 대상의 첫 갈래: 웹훅 확인 요청(check_requested_at IS NOT NULL)이 있는 계좌. 처리하면 지우는 값이라 NULL이 아닌 행이 적다.
-- 둘째 갈래(WAITING_FOR_DEPOSIT 중 확정 대기·만료 판정)는 orders (status, updated_at) 인덱스(V11)로 입금 대기 주문만 읽는다.
-- due_date 인덱스는 걸지 않는다. "due_date <= 지금 - 10분"은 지나간 모든 계좌에 걸려 거르는 힘이 없다.
CREATE INDEX idx_payment_virtual_account_check_requested_at ON payment_virtual_account (check_requested_at);
