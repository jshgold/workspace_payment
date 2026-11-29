package com.payment.order.dto;

import java.time.LocalDateTime;

import com.payment.order.domain.Order;
import com.payment.order.domain.OrderItem;
import com.payment.order.domain.OrderStatus;

public record OrderResponse(
        Long id,
        /** 외부 노출용 주문번호. 결제창을 열 때 PG에 넘기는 orderId와 같은 값이어야 한다. */
        String orderNo,
        Long memberId,
        Long productId,
        int quantity,
        long totalPrice,
        OrderStatus status,
        LocalDateTime createdAt
) {

    public static OrderResponse from(Order order) {
        // TODO 5-3 4번에서 교체: 응답에 항목 목록을 담을 때까지 첫 항목만 내보낸다
        OrderItem item = order.getItems().getFirst();
        return new OrderResponse(
                order.getId(),
                order.getOrderNo(),
                order.getMemberId(),
                item.getProductId(),
                item.getQuantity(),
                order.getTotalPrice(),
                order.getStatus(),
                order.getCreatedAt()
        );
    }
}
