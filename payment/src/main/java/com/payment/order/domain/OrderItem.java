package com.payment.order.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 주문에 담긴 상품 하나와 수량. 주문과 함께 생성되고 상품·수량·단가는 바뀌지 않는다. (intent.md 4절)
 * 바뀌는 것은 {@link #cancelStatus}뿐이고, 주문의 {@code → CANCELED} 전이가 함께 바꾼다.
 */
@Entity
@Table(name = "order_item", uniqueConstraints = {
        @UniqueConstraint(name = "uk_order_item_order_product", columnNames = {"order_id", "product_id"})
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OrderItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false, updatable = false)
    private Order order;

    /** 주문 이력 보존용 참조. 상품은 소프트 삭제되므로 FK가 깨지지 않는다. */
    @Column(name = "product_id", nullable = false, updatable = false)
    private Long productId;

    @Column(nullable = false, updatable = false)
    private int quantity;

    /** 주문 생성 시점의 상품 가격. 상품 가격이 나중에 바뀌어도 주문 금액은 이 값으로 계산한다. */
    @Column(name = "unit_price", nullable = false, updatable = false)
    private long unitPrice;

    @Enumerated(EnumType.STRING)
    @Column(name = "cancel_status", nullable = false, length = 20)
    private OrderItemCancelStatus cancelStatus;

    @Builder(access = AccessLevel.PRIVATE)
    private OrderItem(Order order, Long productId, int quantity, long unitPrice, OrderItemCancelStatus cancelStatus) {
        this.order = order;
        this.productId = productId;
        this.quantity = quantity;
        this.unitPrice = unitPrice;
        this.cancelStatus = cancelStatus;
    }

    /** {@link Order#create}만 부른다. 항목은 주문 없이 생기지 않는다. */
    static OrderItem create(Order order, Long productId, int quantity, long unitPrice) {
        if (order == null) {
            throw new IllegalArgumentException("주문은 필수입니다.");
        }
        if (productId == null) {
            throw new IllegalArgumentException("상품 ID는 필수입니다.");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("주문 수량은 0보다 커야 합니다.");
        }
        if (unitPrice <= 0) {
            throw new IllegalArgumentException("단가는 0보다 커야 합니다.");
        }
        return OrderItem.builder()
                .order(order)
                .productId(productId)
                .quantity(quantity)
                .unitPrice(unitPrice)
                .cancelStatus(OrderItemCancelStatus.NOT_CANCELED)
                .build();
    }

    /** 이 항목의 금액. 단가 × 수량 */
    public long amount() {
        return Math.multiplyExact(unitPrice, (long) quantity);
    }

    /** 주문의 {@code → CANCELED} 전이가 같은 트랜잭션에서 부른다. 이미 취소된 항목은 다시 취소할 수 없다. */
    void cancel() {
        if (this.cancelStatus != OrderItemCancelStatus.NOT_CANCELED) {
            throw new IllegalStateException("이미 취소된 주문 항목입니다. 상품 ID: " + productId);
        }
        this.cancelStatus = OrderItemCancelStatus.CANCELED;
    }
}
