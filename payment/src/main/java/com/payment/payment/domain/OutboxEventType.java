package com.payment.payment.domain;

/** Outbox 사건 종류. 지금은 결제 완료 하나다. 취소 알림 등이 생기면 값을 더한다. (decisions.md "Outbox 중복 행 막기") */
public enum OutboxEventType {
    PAYMENT_COMPLETED
}
