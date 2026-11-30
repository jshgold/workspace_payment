package com.payment.order.dto;

import java.time.LocalDateTime;
import java.util.List;

import com.payment.order.domain.Order;
import com.payment.order.domain.OrderItem;
import com.payment.order.domain.OrderItemCancelStatus;
import com.payment.order.domain.OrderStatus;

public record OrderResponse(
        Long id,
        /** 외부 노출용 주문번호. 결제창을 열 때 PG에 넘기는 orderId와 같은 값이어야 한다. */
        String orderNo,
        Long memberId,
        List<ItemResponse> items,
        /** Σ(unitPrice × quantity). 결제창에 넘기는 금액 */
        long totalPrice,
        OrderStatus status,
        LocalDateTime createdAt
) {

    public record ItemResponse(Long productId, int quantity, long unitPrice, OrderItemCancelStatus cancelStatus) {

        static ItemResponse from(OrderItem item) {
            return new ItemResponse(item.getProductId(), item.getQuantity(), item.getUnitPrice(), item.getCancelStatus());
        }
    }

    /** 항목(지연 로딩)을 읽으므로 트랜잭션 안에서 부른다. (OSIV 비활성화) */
    public static OrderResponse from(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getOrderNo(),
                order.getMemberId(),
                order.getItems().stream().map(ItemResponse::from).toList(),
                order.getTotalPrice(),
                order.getStatus(),
                order.getCreatedAt()
        );
    }
}
