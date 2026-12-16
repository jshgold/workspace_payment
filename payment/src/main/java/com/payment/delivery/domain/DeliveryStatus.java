package com.payment.delivery.domain;

/**
 * 배송 상태. 지금은 {@code READY}(배송 접수) 하나다. (phase-06 6-2, state-transitions.md 5절)
 * 취소·출고 상태는 결제 취소 이벤트를 붙일 때 전이표에 먼저 추가한다.
 */
public enum DeliveryStatus {
    READY
}
