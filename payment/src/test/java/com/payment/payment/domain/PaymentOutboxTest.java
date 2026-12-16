package com.payment.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentOutboxTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 15, 12, 0);
    private static final OutboxRetryPolicy POLICY = new OutboxRetryPolicy(Duration.ofMinutes(1), Duration.ofMinutes(30), 10);

    @Test
    @DisplayName("재시도 간격은 1, 2, 4, 8, 16분 뒤 30분 상한에 머물고, 멈추기까지 9번 기다린 합은 151분이다")
    void backoffSequence() {
        // given
        List<Long> minutes = new ArrayList<>();

        // when
        for (int failed = 1; failed <= 9; failed++) {
            minutes.add(POLICY.backoffAfter(failed).toMinutes());
        }

        // then
        assertThat(minutes).containsExactly(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L, 30L);
        assertThat(minutes.stream().mapToLong(Long::longValue).sum()).isEqualTo(151);
        assertThat(POLICY.backoffAfter(100)).as("큰 횟수에서도 넘치지 않고 상한").isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("새 결제 완료 행은 안 보냄·실패 0회·바로 보낼 수 있음(next_attempt_at = 지금)이다")
    void createdSendableNow() {
        // when
        PaymentOutbox outbox = PaymentOutbox.paymentCompleted(1L, "{\"orderId\":1}", NOW);

        // then
        assertThat(outbox.isSendable()).isTrue();
        assertThat(outbox.getAttemptCount()).isZero();
        assertThat(outbox.getNextAttemptAt()).isEqualTo(NOW);
        assertThat(outbox.getEventType()).isEqualTo(OutboxEventType.PAYMENT_COMPLETED);
    }

    @Test
    @DisplayName("실패할 때마다 다음 시도 시각이 1분, 2분 뒤로 미뤄지고, 10번째 실패에서 failed_at을 찍고 멈춘다")
    void failuresBackOffThenStop() {
        // given
        PaymentOutbox outbox = PaymentOutbox.paymentCompleted(1L, "{}", NOW);

        // when // then
        assertThat(outbox.recordFailure(NOW, POLICY)).isFalse();
        assertThat(outbox.getNextAttemptAt()).isEqualTo(NOW.plusMinutes(1));
        assertThat(outbox.recordFailure(NOW, POLICY)).isFalse();
        assertThat(outbox.getNextAttemptAt()).isEqualTo(NOW.plusMinutes(2));
        for (int i = 3; i <= 9; i++) {
            assertThat(outbox.recordFailure(NOW, POLICY)).isFalse();
        }
        assertThat(outbox.recordFailure(NOW, POLICY)).as("10번째 실패").isTrue();
        assertThat(outbox.getAttemptCount()).isEqualTo(10);
        assertThat(outbox.getFailedAt()).isEqualTo(NOW);
        assertThat(outbox.isSendable()).isFalse();
    }

    @Test
    @DisplayName("보낸 행과 멈춘 행은 보냄·실패 기록을 더 받지 않는다")
    void publishedOrStoppedIsFinal() {
        // given
        PaymentOutbox published = PaymentOutbox.paymentCompleted(1L, "{}", NOW);
        published.markPublished(NOW);
        PaymentOutbox stopped = PaymentOutbox.paymentCompleted(2L, "{}", NOW);
        for (int i = 0; i < 10; i++) {
            stopped.recordFailure(NOW, POLICY);
        }

        // when // then
        assertThat(published.markPublished(NOW.plusMinutes(1))).isFalse();
        assertThat(published.recordFailure(NOW, POLICY)).isFalse();
        assertThat(published.getPublishedAt()).isEqualTo(NOW);
        assertThat(published.getAttemptCount()).isZero();
        assertThat(stopped.markPublished(NOW)).isFalse();
        assertThat(stopped.getPublishedAt()).isNull();
    }

    @Test
    @DisplayName("주문 id 없음, null·빈 문자열·공백 payload, 2000자 넘는 payload는 만들지 않고, 정확히 2000자 payload는 만든다")
    void guards() {
        // given
        String maxPayload = "x".repeat(PaymentOutbox.PAYLOAD_MAX_LENGTH);

        // when
        PaymentOutbox atLimit = PaymentOutbox.paymentCompleted(1L, maxPayload, NOW);

        // then
        assertThat(PaymentOutbox.PAYLOAD_MAX_LENGTH).isEqualTo(2000);
        assertThat(atLimit.getPayload()).hasSize(2000);
        assertThatThrownBy(() -> PaymentOutbox.paymentCompleted(null, "{}", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentOutbox.paymentCompleted(1L, null, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentOutbox.paymentCompleted(1L, "", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentOutbox.paymentCompleted(1L, " ", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentOutbox.paymentCompleted(1L, "x".repeat(2001), NOW)).isInstanceOf(IllegalArgumentException.class);
    }
}
