package com.payment.payment.dto;

import com.payment.order.domain.Order;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 토스 {@code DEPOSIT_CALLBACK} 웹훅 본문. (부록 흐름 한 줄: {@code {createdAt, secret, status, transactionKey, orderId}})
 * <ul>
 *   <li>{@code orderId}: 토스에 보낸 우리 주문번호({@code orders.order_no})다. 주문 PK가 아니다.</li>
 *   <li>{@code status}, {@code transactionKey}, {@code createdAt}은 로그에만 쓴다. 웹훅 내용은 믿지 않고 상태는 입금 대사 조회로 정한다. (결정 5 A')</li>
 *   <li>{@code createdAt}은 형식이 바뀌어도 400이 나지 않게 문자열로 받는다. (400이면 토스가 3일 넘게 다시 보낸다, F4)</li>
 * </ul>
 */
public record DepositCallbackRequest(
        @NotBlank(message = "orderId는 필수입니다.")
        @Size(max = Order.ORDER_NO_LENGTH, message = "orderId는 36자 이하여야 합니다.")
        String orderId,
        String secret,
        String status,
        String transactionKey,
        String createdAt
) {
}
