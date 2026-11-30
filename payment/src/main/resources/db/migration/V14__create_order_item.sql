-- phase-05 5-3: 한 주문에 여러 상품을 담는다. 주문 항목(order_item)을 만들고 기존 주문의 상품·수량을 옮긴 뒤 orders에서 지운다.
-- 운영 데이터가 없어 생성·이관·삭제를 한 마이그레이션으로 한다. (intent.md 7절, 선택 A 2026-11-30)
-- 운영이었다면 어떻게 나눴을지는 docs/order-item-expand-contract.md

-- 1. 주문 항목
--    unit_price: 주문 생성 시점의 상품 가격. 주문 금액 = Σ(unit_price × quantity)
--    cancel_status: 이 항목이 취소됐는가만 뜻한다. (NOT_CANCELED / CANCELED)
--    uk_order_item_order_product가 order_id FK 인덱스를 겸한다. product_id FK에는 별도 인덱스를 둔다.
CREATE TABLE order_item (
    id            BIGINT      NOT NULL AUTO_INCREMENT,
    order_id      BIGINT      NOT NULL,
    product_id    BIGINT      NOT NULL,
    quantity      INT         NOT NULL,
    unit_price    BIGINT      NOT NULL,
    cancel_status VARCHAR(20) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_order_item_order_product UNIQUE (order_id, product_id),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT fk_order_item_product FOREIGN KEY (product_id) REFERENCES product (id),
    CONSTRAINT ck_order_item_quantity CHECK (quantity > 0),
    CONSTRAINT ck_order_item_unit_price CHECK (unit_price > 0),
    CONSTRAINT ck_order_item_cancel_status CHECK (cancel_status IN ('NOT_CANCELED', 'CANCELED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE INDEX idx_order_item_product_id ON order_item (product_id);

-- 2. 이관. 기존 주문은 모두 상품 1개다.
--    단가 = total_price / quantity. 지금까지 total_price는 항상 상품 가격 × 수량(Order.create)이라 나누어떨어진다.
--    부분 취소가 없으므로 주문이 CANCELED면 항목도 CANCELED, 그 밖(FAILED·EXPIRED 포함)은 NOT_CANCELED. (intent.md 5절)
INSERT INTO order_item (order_id, product_id, quantity, unit_price, cancel_status)
SELECT id,
       product_id,
       quantity,
       total_price DIV quantity,
       CASE WHEN status = 'CANCELED' THEN 'CANCELED' ELSE 'NOT_CANCELED' END
  FROM orders;

-- 3. orders에서 상품·수량 제거
--    FK가 idx_orders_product_id를 쓰고 있으므로 FK를 먼저, 컬럼을 참조하는 CHECK도 컬럼보다 먼저 지운다.
ALTER TABLE orders DROP FOREIGN KEY fk_orders_product;
ALTER TABLE orders DROP INDEX idx_orders_product_id;
ALTER TABLE orders DROP CHECK ck_orders_quantity;
ALTER TABLE orders
    DROP COLUMN product_id,
    DROP COLUMN quantity;
