package com.payment.delivery.infrastructure;

import com.payment.common.kafka.KafkaTopics;
import com.payment.common.kafka.UnprocessableMessageException;
import com.payment.delivery.service.DeliveryService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 소비자 그룹 {@code delivery}. 결제 완료 사건을 받아 배송을 접수({@code READY})한다. (phase-06 6-2)
 * <ul>
 *   <li>돌아오면 offset이 커밋된다(ack-mode record). 예외면 공통 에러 핸들러({@code KafkaConfig})가 이 메시지에서 멈춰 다시 시도한다.
 *       읽을 수 없는 payload만 DLT로 간다.</li>
 *   <li>같은 메시지를 다시 받으면 {@link DeliveryService}가 조회로 건너뛴다.</li>
 *   <li>{@code UNIQUE(order_id)} 위반은 "같은 주문 메시지를 소비자 하나가 차례로 처리한다"는 전제가 깨진 것이다(리밸런스 중 겹침, 서버 증설).
 *       정상 처리로 넘기지 않고 {@code log.error}를 남긴다. 행은 이미 있으므로 offset은 넘긴다. (decisions.md "배송 중복 처리")</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentCompletedDeliveryConsumer {

    private final DeliveryService deliveryService;
    private final JsonMapper jsonMapper;

    @KafkaListener(id = "paymentCompletedDelivery", topics = KafkaTopics.PAYMENT_COMPLETED, groupId = KafkaTopics.DELIVERY_GROUP)
    public void onPaymentCompleted(String payload) {
        Long orderId = read(payload).orderId();
        try {
            deliveryService.accept(orderId);
        } catch (DataIntegrityViolationException e) {
            if (!deliveryService.isAccepted(orderId)) {
                throw e; // 중복이 아닌 무결성 위반. 이 메시지에서 멈춰 다시 시도한다
            }
            log.error("[배송] 조회로 걸렀어야 할 중복이 UNIQUE(order_id)에 걸렸다. 같은 주문 메시지를 두 곳에서 동시에 처리했다. orderId={}",
                    orderId, e);
        }
    }

    private PaymentCompletedMessage read(String payload) {
        PaymentCompletedMessage message;
        try {
            message = jsonMapper.readValue(payload, PaymentCompletedMessage.class);
        } catch (JacksonException e) {
            throw new UnprocessableMessageException("결제 완료 payload를 읽을 수 없다: " + payload, e);
        }
        if (message.orderId() == null) {
            throw new UnprocessableMessageException("결제 완료 payload에 orderId가 없다: " + payload, null);
        }
        return message;
    }
}
