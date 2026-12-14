package com.payment.payment.service;

import com.payment.payment.domain.RefundReceiveAccount;

/**
 * @param refundReceiveAccount 요청에 담긴 환불 계좌. 없으면 null. 토스에 넘길지는 선점 때 결제수단·주문 상태로 정한다. (5-4 결정 10)
 */
public record StartCancelCommand(Long orderId, String idempotencyKey, String reason, RefundReceiveAccount refundReceiveAccount) {

    /** 환불 계좌 없는 취소 (카드, 입금 전 취소) */
    public StartCancelCommand(Long orderId, String idempotencyKey, String reason) {
        this(orderId, idempotencyKey, reason, null);
    }
}
