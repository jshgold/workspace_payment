package com.payment.payment.dto;

import com.payment.order.domain.Order;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentVirtualAccount;

/**
 * @param virtualAccount 가상계좌가 발급된 결제면 입금할 계좌, 아니면(카드) null. (phase-05 5-4)
 */
public record PaymentResponse(
        Long orderId,
        Long paymentId,
        String paymentKey,
        long amount,
        OrderStatus orderStatus,
        PaymentStatus paymentStatus,
        VirtualAccountResponse virtualAccount
) {

    public static PaymentResponse of(Order order, Payment payment) {
        return of(order, payment, null);
    }

    /**
     * @param virtualAccount 발급된 계좌. 없으면 null
     */
    public static PaymentResponse of(Order order, Payment payment, PaymentVirtualAccount virtualAccount) {
        return new PaymentResponse(
                order.getId(),
                payment.getId(),
                payment.getPaymentKey(),
                payment.getAmount(),
                order.getStatus(),
                payment.getStatus(),
                virtualAccount == null ? null : VirtualAccountResponse.from(virtualAccount)
        );
    }
}
