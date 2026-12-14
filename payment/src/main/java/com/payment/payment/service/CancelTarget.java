package com.payment.payment.service;

import com.payment.payment.domain.RefundReceiveAccount;

/**
 * 취소 선점에 성공한 요청의 PG 취소 호출과 결과 반영에 필요한 값.
 *
 * @param cancelId             이번 취소 시도 기록({@code payment_cancel})의 ID
 * @param paymentKey           PG가 결제를 식별하는 값
 * @param refundReceiveAccount 토스에 넘길 환불 계좌. 입금 후 가상계좌 취소일 때만 있고 그 밖에는 null (5-4 결정 10)
 */
public record CancelTarget(Long cancelId, Long orderId, String paymentKey, RefundReceiveAccount refundReceiveAccount) {

    public CancelTarget(Long cancelId, Long orderId, String paymentKey) {
        this(cancelId, orderId, paymentKey, null);
    }
}
