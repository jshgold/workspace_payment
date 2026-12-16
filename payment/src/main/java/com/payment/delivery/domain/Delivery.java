package com.payment.delivery.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

/**
 * 결제 완료된 주문의 배송 접수 기록. (phase-06 6-2, decisions.md "배송 기능 범위")
 * <ul>
 *   <li>결제 완료 메시지를 받은 배송 소비자가 만든다. 우리 주문 상태를 읽지 않는다(승인 직후 취소된 주문도 만든다).</li>
 *   <li>주문당 하나. 같은 메시지를 다시 받으면 먼저 조회해 건너뛰고, {@code UNIQUE(order_id)}는 최후의 보루다. (decisions.md "배송 중복 처리")</li>
 *   <li>주문과 FK를 두지 않는다. 다른 도메인이 메시지로만 아는 id라서다(Outbox와 같은 이유로 주문은 지워지지도 않는다).</li>
 * </ul>
 */
@Entity
@Table(name = "delivery",
        uniqueConstraints = @UniqueConstraint(name = "uk_delivery_order", columnNames = "order_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Delivery {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false)
    private Long orderId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private DeliveryStatus status;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Builder(access = AccessLevel.PRIVATE)
    private Delivery(Long orderId, DeliveryStatus status) {
        this.orderId = orderId;
        this.status = status;
    }

    /** 결제 완료로 배송을 접수한다. 시작은 항상 {@code READY}다. */
    public static Delivery ready(Long orderId) {
        if (orderId == null || orderId <= 0) {
            throw new IllegalArgumentException("orderId는 양수여야 한다: " + orderId);
        }
        return Delivery.builder()
                .orderId(orderId)
                .status(DeliveryStatus.READY)
                .build();
    }
}
