package com.payment.order.domain;

/**
 * 주문 항목의 취소 여부. 이 항목이 취소됐는가만 뜻한다. (intent.md 4절)
 * <p>
 * 주문의 결과(결제 대기·실패·만료 등)는 {@link OrderStatus}가, 취소 진행 중·결과 모름은 주문 상태
 * ({@code CANCELING}, {@code CANCEL_UNKNOWN})가 맡는다. 그래서 두 값만 둔다.
 */
public enum OrderItemCancelStatus {

    /** 취소되지 않음. 주문이 FAILED·EXPIRED로 끝나도 이 값 그대로다. */
    NOT_CANCELED,

    /** 취소됨. 다른 상태로 가지 않는다. */
    CANCELED
}
