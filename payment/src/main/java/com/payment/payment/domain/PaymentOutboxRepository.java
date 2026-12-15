package com.payment.payment.domain;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentOutboxRepository extends JpaRepository<PaymentOutbox, Long> {

    /**
     * 지금 보낼 행. 안 보냈고, 멈추지 않았고, 백오프 시각이 지난 행을 오래 기다린 순서로.
     * 인덱스 {@code (published_at, failed_at, next_attempt_at)}(V17)를 그대로 따라간다.
     */
    @Query("""
            select o from PaymentOutbox o
            where o.publishedAt is null and o.failedAt is null and o.nextAttemptAt <= :now
            order by o.nextAttemptAt, o.id
            """)
    List<PaymentOutbox> findSendable(@Param("now") LocalDateTime now, Limit limit);

    Optional<PaymentOutbox> findByOrderIdAndEventType(Long orderId, OutboxEventType eventType);
}
