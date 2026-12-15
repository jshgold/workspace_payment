package com.payment.payment.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

/**
 * 결제 완료 Outbox. (phase-06 6-1, decisions.md "Outbox 칼럼")
 * <ul>
 *   <li>우리 주문을 PAID로 바꾸는 트랜잭션에서 함께 INSERT한다. 결제 완료가 커밋되면 이 행도 있고, 롤백되면 없다.</li>
 *   <li>상태 enum이 없다. 안 보냄({@code publishedAt}·{@code failedAt} 모두 NULL) / 보냄({@code publishedAt}) / 멈춤({@code failedAt}).</li>
 *   <li>{@code payload}는 그 시점의 사실이다. 워커는 지금의 주문 상태를 읽지 않는다(승인 직후 취소돼도 결제 완료 알림은 보낸다).</li>
 * </ul>
 */
@Entity
@Table(name = "payment_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uk_payment_outbox_order_event", columnNames = {"order_id", "event_type"}),
        indexes = @Index(name = "idx_payment_outbox_sendable", columnList = "published_at, failed_at, next_attempt_at"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentOutbox {

    public static final int PAYLOAD_MAX_LENGTH = 2000;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false)
    private Long orderId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, length = 30)
    private OutboxEventType eventType;

    @Column(name = "payload", nullable = false, length = PAYLOAD_MAX_LENGTH)
    private String payload;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "published_at")
    private LocalDateTime publishedAt;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    /** 이 시각부터 보낼 수 있다. 실패 백오프 용도로만 쓴다(워커가 하나라 임대로 쓰지 않는다). */
    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt;

    @Column(name = "failed_at")
    private LocalDateTime failedAt;

    @Builder(access = AccessLevel.PRIVATE)
    private PaymentOutbox(Long orderId, OutboxEventType eventType, String payload, LocalDateTime nextAttemptAt) {
        this.orderId = orderId;
        this.eventType = eventType;
        this.payload = payload;
        this.attemptCount = 0;
        this.nextAttemptAt = nextAttemptAt;
    }

    /** 결제 완료 사건. 바로 보내도 되도록 {@code nextAttemptAt}을 지금으로 둔다. */
    public static PaymentOutbox paymentCompleted(Long orderId, String payload, LocalDateTime now) {
        if (orderId == null) {
            throw new IllegalArgumentException("orderId는 필수다");
        }
        if (payload == null || payload.isBlank() || payload.length() > PAYLOAD_MAX_LENGTH) {
            throw new IllegalArgumentException("payload는 비어 있지 않고 " + PAYLOAD_MAX_LENGTH + "자 이하여야 한다");
        }
        if (now == null) {
            throw new IllegalArgumentException("now는 필수다");
        }
        return PaymentOutbox.builder()
                .orderId(orderId)
                .eventType(OutboxEventType.PAYMENT_COMPLETED)
                .payload(payload)
                .nextAttemptAt(now)
                .build();
    }

    public boolean isSendable() {
        return publishedAt == null && failedAt == null;
    }

    /** 보냄. 이미 보냈거나 멈춘 행이면 바꾸지 않는다. */
    public boolean markPublished(LocalDateTime now) {
        if (!isSendable()) {
            return false;
        }
        this.publishedAt = now;
        return true;
    }

    /**
     * 보내기 실패. 실패 횟수를 늘리고 다음 시도 시각을 미룬다. 멈춤 기준에 닿으면 {@code failedAt}을 찍는다.
     *
     * @return 이번 실패로 멈췄으면 true
     */
    public boolean recordFailure(LocalDateTime now, OutboxRetryPolicy policy) {
        if (!isSendable()) {
            return false;
        }
        this.attemptCount++;
        if (policy.shouldStop(attemptCount)) {
            this.failedAt = now;
            return true;
        }
        this.nextAttemptAt = now.plus(policy.backoffAfter(attemptCount));
        return false;
    }
}
