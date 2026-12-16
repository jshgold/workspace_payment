-- phase-06 6-2: 배송 접수. Kafka payment-completed의 소비자 그룹 delivery가 결제 완료 메시지를 받아 만든다. (decisions.md "배송 기능 범위")
-- status는 READY 하나로 시작한다. 취소·출고는 결제 취소 이벤트를 붙일 때 state-transitions.md 5절을 먼저 고치고 늘린다.
-- uk_delivery_order는 최후의 보루다. 같은 메시지 재수신은 소비자가 먼저 조회해 건너뛴다. (decisions.md "배송 중복 처리")
-- orders FK는 두지 않는다. 배송은 메시지로만 주문 id를 안다.
CREATE TABLE delivery (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    order_id   BIGINT      NOT NULL,
    status     VARCHAR(20) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_delivery_order UNIQUE (order_id),
    CONSTRAINT ck_delivery_status CHECK (status IN ('READY'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
