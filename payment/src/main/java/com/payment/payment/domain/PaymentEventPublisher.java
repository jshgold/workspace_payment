package com.payment.payment.domain;

/**
 * 결제 완료 사건을 받는 쪽들에게 넘기는 출구. Outbox 워커가 부른다. (phase-06 6-2, decisions.md "Outbox 워커의 역할 (6-2)")
 * 돌아오면 받았다는 뜻이다(Kafka ack). 받았는지 모르면(타임아웃 포함) 예외를 던진다. 워커가 실패로 세어 다시 보낸다.
 */
public interface PaymentEventPublisher {

    void publishPaid(PaymentCompletedEvent event);
}
