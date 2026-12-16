package com.payment.payment.infrastructure;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.payment.common.kafka.KafkaTopics;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentEventPublisher;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * 결제 완료 사건을 Kafka {@code payment-completed}로 보낸다. 키는 주문 id라 같은 주문의 메시지는 같은 파티션에 차례로 쌓인다.
 * 브로커의 ack(acks=all)를 받을 때까지 기다린다. 워커는 돌아온 뒤에야 {@code published_at}을 찍는다.
 * 기다리는 시간의 상한은 producer 설정({@code delivery.timeout.ms})이 정하고, 여기의 대기는 그보다 조금 길게 둔 안전망이다.
 */
@Component
@RequiredArgsConstructor
public class KafkaPaymentEventPublisher implements PaymentEventPublisher {

    private static final long SEND_WAIT_SECONDS = 15;

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final JsonMapper jsonMapper;

    @Override
    public void publishPaid(PaymentCompletedEvent event) {
        String key = String.valueOf(event.orderId());
        String value = jsonMapper.writeValueAsString(event);
        try {
            kafkaTemplate.send(KafkaTopics.PAYMENT_COMPLETED, key, value).get(SEND_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EventPublishException(event.orderId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new EventPublishException(event.orderId(), e);
        }
    }

    /** Kafka가 받았는지 확인하지 못했다. 받았을 수도 있다(그러면 다음 회차 재발행이 허용한 중복이 된다). */
    static class EventPublishException extends RuntimeException {
        EventPublishException(Long orderId, Throwable cause) {
            super("Kafka 발행을 확인하지 못했다. orderId=" + orderId, cause);
        }
    }
}
