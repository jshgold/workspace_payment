package com.payment.payment.infrastructure;

import com.payment.common.kafka.KafkaTopics;
import com.payment.common.kafka.UnprocessableMessageException;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentNotifier;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 소비자 그룹 {@code slack-notifier}. 결제 완료 사건을 받아 슬랙(웹훅 URL이 없으면 로그)으로 알린다. (phase-06 6-2)
 * <ul>
 *   <li>우리 주문 상태를 읽지 않는다. 승인 직후 취소된 주문도 결제 완료 알림은 나간다. (decisions.md "승인 직후 취소된 주문의 결제 완료 알림")</li>
 *   <li>던진 예외는 공통 에러 핸들러({@code KafkaConfig})가 나눈다. 읽을 수 없는 payload·슬랙 4xx는 DLT, 그 밖은 이 메시지에서 멈춰 다시 시도.</li>
 *   <li>같은 메시지를 두 번 받으면 알림도 두 번 나간다. 슬랙에는 멱등키가 없어 허용한 중복이다. (decisions.md "슬랙 중복 허용 범위")</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class PaymentCompletedSlackConsumer {

    private final PaymentNotifier paymentNotifier;
    private final JsonMapper jsonMapper;

    @KafkaListener(id = "paymentCompletedSlack", topics = KafkaTopics.PAYMENT_COMPLETED, groupId = KafkaTopics.SLACK_NOTIFIER_GROUP)
    public void onPaymentCompleted(String payload) {
        paymentNotifier.notifyPaid(read(payload));
    }

    private PaymentCompletedEvent read(String payload) {
        try {
            return jsonMapper.readValue(payload, PaymentCompletedEvent.class);
        } catch (JacksonException e) {
            throw new UnprocessableMessageException("결제 완료 payload를 읽을 수 없다: " + payload, e);
        }
    }
}
