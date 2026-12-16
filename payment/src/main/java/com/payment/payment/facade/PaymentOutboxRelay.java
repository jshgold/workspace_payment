package com.payment.payment.facade;

import java.time.LocalDateTime;
import java.util.List;

import com.payment.payment.domain.PaymentEventPublisher;
import com.payment.payment.service.OutboxMessage;
import com.payment.payment.service.PaymentOutboxService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Outbox 워커 한 회차. 안 보낸 행을 읽어 {@link PaymentEventPublisher}(Kafka)로 보낸다. (phase-06 6-1, 6-2에서 슬랙 → Kafka)
 * 슬랙·배송은 Kafka의 각 소비자 그룹이 받는다. 워커는 받는 쪽이 몇인지 모르고, Kafka가 받았는지만 기록한다.
 * <ol>
 *   <li>짧은 읽기 트랜잭션으로 보낼 행을 고른다.</li>
 *   <li>트랜잭션 밖에서 행마다 Kafka로 보내고 ack를 기다린다. (ARCHITECTURE 7-4)</li>
 *   <li>성공이면 짧은 트랜잭션으로 {@code published_at}, 실패(종류 구분 없음)면 실패 횟수·다음 시도 시각을 남긴다.</li>
 * </ol>
 * 보낸 직후 {@code published_at} 기록 전에 서버가 죽거나 기록이 실패하면 다음 회차에 한 번 더 보낸다. 허용한 중복이다.
 * (decisions.md "슬랙 중복 허용 범위") 배송은 받는 쪽에서 거른다(decisions.md "배송 중복 처리"). 스케줄러에 이 작업은 하나라 같은 행을 두 스레드가 동시에 집지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentOutboxRelay {

    private final PaymentOutboxService outboxService;
    private final PaymentEventPublisher eventPublisher;

    /** @return 이번 회차에 보낸 행 수 */
    public int relay() {
        List<OutboxMessage> messages = outboxService.findSendable(LocalDateTime.now());
        int published = 0;
        for (OutboxMessage message : messages) {
            if (send(message)) {
                published++;
            }
        }
        if (!messages.isEmpty()) {
            log.info("[Outbox] 회차 끝. 대상 {}건, 보냄 {}건", messages.size(), published);
        }
        return published;
    }

    private boolean send(OutboxMessage message) {
        try {
            eventPublisher.publishPaid(outboxService.readPaymentCompleted(message));
        } catch (RuntimeException e) {
            log.warn("[Outbox] Kafka 발행 실패. id={}, orderId={}", message.id(), message.orderId(), e);
            recordFailureSafely(message);
            return false;
        }
        try {
            outboxService.markPublished(message.id());
        } catch (RuntimeException e) {
            // Kafka는 받았다. 기록이 없으니 다음 회차에 한 번 더 나간다(허용한 중복).
            log.error("[Outbox] Kafka에 보냈지만 보낸 기록을 남기지 못했다. 다음 회차에 한 번 더 보낸다. id={}, orderId={}",
                    message.id(), message.orderId(), e);
            return false;
        }
        return true;
    }

    private void recordFailureSafely(OutboxMessage message) {
        try {
            outboxService.recordFailure(message.id());
        } catch (RuntimeException e) {
            // 실패 횟수가 늘지 않았을 뿐, 행은 안 보냄 그대로라 다음 회차에 다시 보낸다.
            log.error("[Outbox] 실패 기록을 남기지 못했다. id={}, orderId={}", message.id(), message.orderId(), e);
        }
    }
}
