package com.payment.order.domain;

/**
 * 주문 생성 때 주문할 수 없는 상품 하나. 락 없이 읽은 재고라서 응답 시점에 이미 낡았을 수 있다. (화면 편의)
 *
 * @param availableStock 확인 시점의 상품 재고
 */
public record StockShortage(Long productId, int requestedQuantity, int availableStock, StockShortageReason reason) {
}
