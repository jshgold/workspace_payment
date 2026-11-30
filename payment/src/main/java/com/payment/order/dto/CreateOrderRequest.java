package com.payment.order.dto;

import java.util.List;

import com.payment.order.domain.Order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 금액 필드는 의도적으로 없다. 결제 금액은 서버가 항목별 상품 가격 × 수량의 합으로 계산한다.
 * 같은 상품 중복은 Bean Validation으로 표현하기 어려워 도메인({@link Order#create})이 400으로 거절한다.
 */
public record CreateOrderRequest(
        @NotNull(message = "회원 ID는 필수입니다.")
        @Positive(message = "회원 ID는 0보다 커야 합니다.")
        Long memberId,

        @NotEmpty(message = "주문 항목은 1개 이상이어야 합니다.")
        @Size(max = Order.MAX_ITEMS, message = "주문 항목은 최대 " + Order.MAX_ITEMS + "개입니다.")
        List<@NotNull(message = "주문 항목은 비어 있을 수 없습니다.") @Valid Item> items
) {

    public record Item(
            @NotNull(message = "상품 ID는 필수입니다.")
            @Positive(message = "상품 ID는 0보다 커야 합니다.")
            Long productId,

            @NotNull(message = "주문 수량은 필수입니다.")
            @Positive(message = "주문 수량은 0보다 커야 합니다.")
            Integer quantity
    ) {
    }
}
