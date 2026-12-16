package com.payment.delivery.infrastructure;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.payment.common.kafka.UnprocessableMessageException;
import com.payment.delivery.service.DeliveryService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import tools.jackson.databind.json.JsonMapper;

/**
 * 배송 소비자가 예외를 어떻게 나누는지 본다. (phase-06 6-2, decisions.md "배송 중복 처리")
 * 돌아오면 offset이 넘어가고, 던지면 공통 에러 핸들러가 다시 시도하거나(그 밖) DLT로 옮긴다(UnprocessableMessageException).
 */
@ExtendWith(MockitoExtension.class)
class PaymentCompletedDeliveryConsumerTest {

    private static final String PAYLOAD = "{\"orderId\":7,\"paymentId\":3,\"paymentKey\":\"pk-7\",\"amount\":20000}";

    @Mock
    private DeliveryService deliveryService;

    private PaymentCompletedDeliveryConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new PaymentCompletedDeliveryConsumer(deliveryService, JsonMapper.builder().build());
    }

    @Test
    @DisplayName("결제 완료 payload에서 주문 id만 읽어 배송을 접수한다(다른 칸은 무시)")
    void acceptsOrderId() {
        // given // when
        consumer.onPaymentCompleted(PAYLOAD);

        // then
        verify(deliveryService).accept(7L);
    }

    @Test
    @DisplayName("앞단 조회를 지나 UNIQUE(order_id)에 걸렸고 행이 이미 있으면 예외 없이 돌아온다(log.error 후 offset 넘김)")
    void uniqueViolationWithExistingRowIsSwallowed() {
        // given
        given(deliveryService.accept(7L)).willThrow(new DataIntegrityViolationException("uk_delivery_order"));
        given(deliveryService.isAccepted(7L)).willReturn(true);

        // when // then
        assertThatCode(() -> consumer.onPaymentCompleted(PAYLOAD)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("무결성 위반인데 행이 없으면(중복이 아닌 위반) 그대로 던져 이 메시지에서 다시 시도하게 한다")
    void otherIntegrityViolationIsRethrown() {
        // given
        given(deliveryService.accept(7L)).willThrow(new DataIntegrityViolationException("다른 제약"));
        given(deliveryService.isAccepted(7L)).willReturn(false);

        // when // then
        assertThatThrownBy(() -> consumer.onPaymentCompleted(PAYLOAD))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("JSON이 아니거나 주문 id가 없는 payload는 UnprocessableMessageException(→ DLT)이고 배송을 부르지 않는다")
    void unreadablePayloadIsUnprocessable() {
        // given // when // then
        assertThatThrownBy(() -> consumer.onPaymentCompleted("not-json")).isInstanceOf(UnprocessableMessageException.class);
        assertThatThrownBy(() -> consumer.onPaymentCompleted("{\"amount\":1}")).isInstanceOf(UnprocessableMessageException.class);
        verify(deliveryService, never()).accept(org.mockito.ArgumentMatchers.anyLong());
    }
}
