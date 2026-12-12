package com.payment.payment.domain;

import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentVirtualAccountRepository extends JpaRepository<PaymentVirtualAccount, Long> {

    Optional<PaymentVirtualAccount> findByPaymentId(Long paymentId);

    /** 토스 웹훅 본문의 {@code orderId}(우리 {@code orders.order_no})로 계좌 행을 찾는다. 카드 결제나 아직 발급 전이면 비어 있다. */
    @Query("""
            select va from PaymentVirtualAccount va, Payment p, Order o
            where va.paymentId = p.id and p.orderId = o.id and o.orderNo = :orderNo
            """)
    Optional<PaymentVirtualAccount> findByOrderNo(@Param("orderNo") String orderNo);

    /**
     * 웹훅의 확인 요청 시각만 찍는다. 더티 체킹은 행 전체를 UPDATE해서, 읽은 뒤 입금 대사가 커밋한
     * {@code deposit_seen_at}을 읽었던 값(NULL)으로 덮어쓸 수 있다. 그래서 이 컬럼만 바꾼다. (5-4 5단계 ④)
     */
    @Modifying
    @Query("""
            update PaymentVirtualAccount va
            set va.checkRequestedAt = :requestedAt, va.updatedAt = :requestedAt
            where va.id = :id
            """)
    int markCheckRequested(@Param("id") Long id, @Param("requestedAt") LocalDateTime requestedAt);
}
