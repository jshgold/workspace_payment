package com.payment.payment.service;

import java.time.LocalDateTime;
import java.util.List;

import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentOutbox;
import com.payment.payment.domain.PaymentOutboxRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

/**
 * 결제 완료 Outbox의 DB 쪽. (phase-06 6-1)
 * <ul>
 *   <li>{@link #recordPaymentCompleted}: 우리 주문을 PAID로 바꾸는 트랜잭션에 참여해 행을 남긴다. 결제 완료와 함께 커밋·롤백된다.</li>
 *   <li>나머지는 워커({@code PaymentOutboxRelay})가 Kafka 발행 앞뒤로 부르는 짧은 트랜잭션이다. Kafka 발행 중에는 트랜잭션을 쥐지 않는다. (6-2에서 슬랙 → Kafka)</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentOutboxService {

    private final PaymentOutboxRepository outboxRepository;
    private final OutboxProperties properties;
    private final JsonMapper jsonMapper;

    /** 호출한 쪽 트랜잭션(→ PAID)에 참여한다. 혼자 불리면 새 트랜잭션이지만, 그렇게 쓰는 곳은 없다. */
    @Transactional
    public void recordPaymentCompleted(PaymentCompletedEvent event) {
        String payload = jsonMapper.writeValueAsString(event);
        outboxRepository.save(PaymentOutbox.paymentCompleted(event.orderId(), payload, LocalDateTime.now()));
    }

    @Transactional(readOnly = true)
    public List<OutboxMessage> findSendable(LocalDateTime now) {
        return outboxRepository.findSendable(now, Limit.of(properties.batchSize())).stream()
                .map(o -> new OutboxMessage(o.getId(), o.getOrderId(), o.getPayload()))
                .toList();
    }

    public PaymentCompletedEvent readPaymentCompleted(OutboxMessage message) {
        return jsonMapper.readValue(message.payload(), PaymentCompletedEvent.class);
    }

    @Transactional
    public void markPublished(Long id) {
        PaymentOutbox outbox = outboxRepository.findById(id).orElseThrow();
        if (!outbox.markPublished(LocalDateTime.now())) {
            log.warn("[Outbox] 보낸 기록을 남기려는데 이미 보냈거나 멈춘 행이다. id={}, orderId={}", id, outbox.getOrderId());
        }
    }

    @Transactional
    public void recordFailure(Long id) {
        PaymentOutbox outbox = outboxRepository.findById(id).orElseThrow();
        boolean stopped = outbox.recordFailure(LocalDateTime.now(), properties.retryPolicy());
        if (stopped) {
            log.error("[Outbox] {}회 실패해 멈춘다. 원인을 고친 뒤 SQL로 failed_at = NULL, attempt_count = 0으로 되돌린다. id={}, orderId={}",
                    outbox.getAttemptCount(), id, outbox.getOrderId());
        } else {
            log.warn("[Outbox] 보내기 실패 {}회. 다음 시도 {}. id={}, orderId={}",
                    outbox.getAttemptCount(), outbox.getNextAttemptAt(), id, outbox.getOrderId());
        }
    }
}
