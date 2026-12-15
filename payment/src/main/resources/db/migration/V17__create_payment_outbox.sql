-- phase-06 6-1: 결제 완료 Outbox. 우리 주문을 PAID로 바꾸는 트랜잭션(카드 승인, 승인 대사, 입금 확정)에서 함께 INSERT하고,
-- 워커가 읽어 슬랙(고객 결제 완료 알림의 대역)으로 보낸다. (decisions.md "Outbox 칼럼", docs/payment-outbox-discussion.md)
--
-- 상태 enum은 두지 않는다. 칼럼 값으로 표현한다.
--   안 보냄: published_at IS NULL AND failed_at IS NULL / 보냄: published_at 있음 / 멈춤: failed_at 있음
-- payload: 사건 JSON(PaymentCompletedEvent). 작은 고정 구조라 VARCHAR로 둔다.
-- attempt_count·next_attempt_at: 슬랙 실패 시 1분부터 두 배씩 최대 30분 간격, 10회 실패하면 failed_at을 찍고 멈춘다.
--   next_attempt_at은 백오프 용도로만 쓴다(임대 아님, 워커 하나). 생성 때는 생성 시각 = 바로 보내도 됨.
--   멈춘 행은 원인을 고친 뒤 사람이 SQL로 되돌린다: UPDATE payment_outbox SET failed_at = NULL, attempt_count = 0, next_attempt_at = NOW(6) WHERE id = ?
-- orders FK는 두지 않는다. 주문은 지우지 않으므로(소프트 삭제도 없음) 막을 상황이 없고, Outbox는 그 시점 사실의 기록이다.
CREATE TABLE payment_outbox (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    order_id        BIGINT        NOT NULL,
    event_type      VARCHAR(30)   NOT NULL,
    payload         VARCHAR(2000) NOT NULL,
    created_at      DATETIME(6)   NOT NULL,
    published_at    DATETIME(6)   NULL,
    attempt_count   INT           NOT NULL,
    next_attempt_at DATETIME(6)   NOT NULL,
    failed_at       DATETIME(6)   NULL,
    PRIMARY KEY (id),
    -- 같은 주문에 같은 사건 행이 둘 생기지 않게. 정상 흐름(→ PAID 세 경로가 상태 조건으로 한 번만 성공)에서는 걸리지 않는 안전망.
    CONSTRAINT uk_payment_outbox_order_event UNIQUE (order_id, event_type),
    CONSTRAINT ck_payment_outbox_event_type CHECK (event_type IN ('PAYMENT_COMPLETED')),
    CONSTRAINT ck_payment_outbox_attempt_count CHECK (attempt_count >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- 워커 대상 조회: WHERE published_at IS NULL AND failed_at IS NULL AND next_attempt_at <= ? ORDER BY next_attempt_at, id
-- 같은 값 조건(IS NULL 둘) 앞, 범위 조건 맨 뒤. 정렬도 인덱스 순서(보조 인덱스 끝에 PK id가 붙는다). (decisions.md "Outbox 대상 조회 인덱스")
CREATE INDEX idx_payment_outbox_sendable ON payment_outbox (published_at, failed_at, next_attempt_at);
