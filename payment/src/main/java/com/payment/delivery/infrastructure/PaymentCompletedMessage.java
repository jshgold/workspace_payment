package com.payment.delivery.infrastructure;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 배송이 결제 완료 메시지에서 읽는 것. 결제 도메인의 사건 클래스에 기대지 않고 필요한 칸(주문 id)만 읽는다.
 * 결제 쪽이 칸을 더해도 배송은 영향받지 않는다.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PaymentCompletedMessage(Long orderId) {
}
