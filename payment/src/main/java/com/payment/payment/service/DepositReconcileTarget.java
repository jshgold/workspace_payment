package com.payment.payment.service;

import java.time.LocalDateTime;

import com.payment.order.domain.OrderStatus;

/**
 * 입금 대사 대상 하나. 트랜잭션 밖에서 PG를 조회하고 무엇을 할지 고르는 데 필요한 값만 담는다. (phase-05 5-4 6단계)
 *
 * @param orderStatus      고를 때의 주문 상태. 전이할 때는 락을 잡고 다시 확인한다
 * @param amount           서버가 주문에서 계산한 금액. PG 금액과 비교한다
 * @param virtualAccountId 계좌 행 id. 표시 컬럼을 한 컬럼씩 바꿀 때 쓴다
 * @param checkRequestedAt 고를 때 읽은 웹훅 확인 요청 시각. 지울 때 이 값과 같을 때만 지운다. 없으면 null
 * @param depositSeenAt    입금 대사가 DONE을 처음 본 시각. 없으면 null
 * @param dueDate          입금 기한
 */
public record DepositReconcileTarget(Long orderId, OrderStatus orderStatus, String paymentKey, long amount,
                                     Long virtualAccountId, LocalDateTime checkRequestedAt,
                                     LocalDateTime depositSeenAt, LocalDateTime dueDate) {
}
