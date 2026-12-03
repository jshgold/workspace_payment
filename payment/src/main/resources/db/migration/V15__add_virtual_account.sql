-- phase-05 5-4: 가상계좌 결제. (intent.md 4·5절, 결정 1)
-- 결제수단(payment.method)을 더하고, 발급된 계좌는 새 테이블 payment_virtual_account(Payment와 1:1)에 둔다.
-- 계좌 컬럼을 payment에 두면 카드 행 때문에 NOT NULL을 걸 수 없다. 별도 테이블은 계좌가 발급된 순간에만 행을 만든다.

-- 1. 결제수단. 기존 행은 모두 카드 결제다. (가상계좌는 이 버전 전에는 없었다)
ALTER TABLE payment ADD COLUMN method VARCHAR(20) NULL;

UPDATE payment SET method = 'CARD';

ALTER TABLE payment
    MODIFY COLUMN method VARCHAR(20) NOT NULL,
    ADD CONSTRAINT ck_payment_method CHECK (method IN ('CARD', 'VIRTUAL_ACCOUNT'));

-- 2. 입금 대기 상태. CHECK 제약은 수정할 수 없어 지우고 다시 만든다. 데이터는 바뀌지 않는다.
ALTER TABLE orders DROP CHECK ck_orders_status;
ALTER TABLE orders
    ADD CONSTRAINT ck_orders_status CHECK (status IN (
        'PENDING', 'PAYING', 'PAYMENT_UNKNOWN', 'WAITING_FOR_DEPOSIT', 'PAID', 'FAILED', 'EXPIRED',
        'CANCELING', 'CANCEL_UNKNOWN', 'CANCEL_REVIEW', 'CANCELED'));

ALTER TABLE payment DROP CHECK ck_payment_status;
ALTER TABLE payment
    ADD CONSTRAINT ck_payment_status CHECK (status IN (
        'REQUESTED', 'UNKNOWN', 'WAITING_FOR_DEPOSIT', 'APPROVED', 'FAILED', 'CANCELED'));

-- 3. 발급된 가상계좌. Payment가 WAITING_FOR_DEPOSIT이 되는 트랜잭션에서 만든다.
--    secret: 웹훅 진위 확인 값. 토스 승인 응답에만 있다. NULL = 승인 응답을 놓쳐 대사 조회로 들어온 주문.
--    check_requested_at: 웹훅이 "다시 확인해 달라"고 한 시각. deposit_seen_at: 입금 대사가 DONE을 처음 본 시각.
--    입금 대사(구현 순서 6단계)의 대상 조회 인덱스는 그 단계에서 실행 계획을 보고 정한다.
--    컬럼 길이는 토스 문서로 확인하지 못해 여유를 두었다. (bank_code는 두 자리 코드, account_number·secret은 토스 최대 길이 이하로 예상)
CREATE TABLE payment_virtual_account (
    id                 BIGINT       NOT NULL AUTO_INCREMENT,
    payment_id         BIGINT       NOT NULL,
    bank_code          VARCHAR(10)  NOT NULL,
    account_number     VARCHAR(50)  NOT NULL,
    due_date           DATETIME(6)  NOT NULL,
    secret             VARCHAR(100) NULL,
    check_requested_at DATETIME(6)  NULL,
    deposit_seen_at    DATETIME(6)  NULL,
    created_at         DATETIME(6)  NOT NULL,
    updated_at         DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_payment_virtual_account_payment_id UNIQUE (payment_id),
    CONSTRAINT fk_payment_virtual_account_payment FOREIGN KEY (payment_id) REFERENCES payment (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
