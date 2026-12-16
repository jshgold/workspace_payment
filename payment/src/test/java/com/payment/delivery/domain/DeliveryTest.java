package com.payment.delivery.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class DeliveryTest {

    @Test
    @DisplayName("결제 완료로 접수한 배송은 그 주문 id를 갖고 READY로 시작한다")
    void readyStartsAsReady() {
        // given // when
        Delivery delivery = Delivery.ready(7L);

        // then
        assertThat(delivery.getOrderId()).isEqualTo(7L);
        assertThat(delivery.getStatus()).isEqualTo(DeliveryStatus.READY);
    }

    @ParameterizedTest(name = "orderId={0}")
    @NullSource
    @ValueSource(longs = {0L, -1L})
    @DisplayName("주문 id가 없거나 양수가 아니면 만들지 않는다")
    void rejectsInvalidOrderId(Long orderId) {
        // given // when // then
        assertThatThrownBy(() -> Delivery.ready(orderId)).isInstanceOf(IllegalArgumentException.class);
    }
}
