package com.payment.payment.domain;

/**
 * 결제가 완료(우리 주문 PAID, Payment APPROVED)됐다는 사건. Outbox {@code payload}(JSON)의 형태다. (phase-06 6-1)
 * 결제 완료 트랜잭션에서 Outbox 행으로 함께 커밋되고, 워커가 읽어 알림으로 보낸다.
 */
public record PaymentCompletedEvent(Long orderId, Long paymentId, String paymentKey, long amount) {
}
