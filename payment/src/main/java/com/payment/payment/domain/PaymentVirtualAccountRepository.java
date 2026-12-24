package com.payment.payment.domain;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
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

    List<PaymentVirtualAccount> findAllByPaymentIdIn(Collection<Long> paymentIds);

    /**
     * 입금 대사 대상 주문 id를 락 없이 고른다. (phase-05 5-4 6단계, virtual-account.md "입금 대사")
     * <ol>
     *   <li>웹훅 확인 요청이 있는 {@code WAITING_FOR_DEPOSIT}·{@code PAID}·{@code FAILED} 주문. 인덱스 {@code (check_requested_at)}(V16)로 찾는다.</li>
     *   <li>{@code WAITING_FOR_DEPOSIT} 중 입금을 본 지 확정 대기 시간이 지났거나, 입금을 못 봤고 기한 + 여유 시간이 지난 주문.
     *       인덱스 {@code (status, updated_at)}(V11)로 입금 대기 주문만 읽는다.</li>
     * </ol>
     * 두 갈래를 UNION으로 합치고 {@code id > afterId} 순서로 묶음씩 읽는다. (승인·취소 대사와 같은 방식)
     */
    @Query(nativeQuery = true, value = """
            SELECT t.order_id FROM (
                SELECT o.id AS order_id
                  FROM payment_virtual_account va
                  JOIN payment p ON p.id = va.payment_id
                  JOIN orders o ON o.id = p.order_id
                 WHERE va.check_requested_at IS NOT NULL
                   AND o.status IN ('WAITING_FOR_DEPOSIT', 'PAID', 'FAILED')
                   AND o.id > :afterId
                UNION
                SELECT o.id AS order_id
                  FROM orders o
                  JOIN payment p ON p.order_id = o.id
                  JOIN payment_virtual_account va ON va.payment_id = p.id
                 WHERE o.status = 'WAITING_FOR_DEPOSIT'
                   AND o.id > :afterId
                   AND (va.deposit_seen_at <= :confirmBefore
                        OR (va.deposit_seen_at IS NULL AND va.due_date <= :expireBefore))
            ) t
            ORDER BY t.order_id
            LIMIT :size
            """)
    List<Long> findDepositTargetOrderIds(@Param("afterId") long afterId,
                                         @Param("confirmBefore") LocalDateTime confirmBefore,
                                         @Param("expireBefore") LocalDateTime expireBefore,
                                         @Param("size") int size);

    /** 입금 대사가 DONE을 처음 봤다. 이미 찍혀 있으면 그대로 둔다(확정 대기는 처음 본 시각부터 센다). 한 컬럼만 바꾼다. */
    @Modifying
    @Query("""
            update PaymentVirtualAccount va
            set va.depositSeenAt = :seenAt, va.updatedAt = :seenAt
            where va.id = :id and va.depositSeenAt is null
            """)
    int markDepositSeen(@Param("id") Long id, @Param("seenAt") LocalDateTime seenAt);

    /** 입금 대사 조회가 WAITING_FOR_DEPOSIT이다(입금 전이거나 은행이 입금을 취소함). 한 컬럼만 바꾼다. */
    @Modifying
    @Query("""
            update PaymentVirtualAccount va
            set va.depositSeenAt = null, va.updatedAt = :now
            where va.id = :id
            """)
    int clearDepositSeen(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 웹훅 확인 요청을 지운다. <b>읽은 값과 같을 때만</b> 지운다.
     * 조회하는 사이 새 웹훅이 시각을 바꿨으면 지우지 않아 다음 회차에 다시 본다. (결정 5-3)
     */
    @Modifying
    @Query("""
            update PaymentVirtualAccount va
            set va.checkRequestedAt = null, va.updatedAt = :now
            where va.id = :id and va.checkRequestedAt = :readValue
            """)
    int clearCheckRequested(@Param("id") Long id, @Param("readValue") LocalDateTime readValue,
                            @Param("now") LocalDateTime now);
}
