package com.payment.payment.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentCancel;
import com.payment.payment.domain.PaymentCancelRepository;
import com.payment.payment.domain.PaymentCancelStatus;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.PgVirtualAccount;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 대사에서 DB를 건드리는 짧은 트랜잭션들. PG 조회는 여기에 넣지 않고 {@code PaymentReconciliationFacade}가 메서드 사이에서 한다.
 * <p>
 * <b>비관적 락으로 통일한다.</b> (intent 8절 "대사·만료의 상태 전이 방식") 대상 id는 락 없이 고르고,
 * 확정할 때 주문마다 {@code FOR UPDATE} → 현재 상태 재확인 → 도메인 메서드로 전이한다.
 * 고른 뒤 다른 경로(다른 대사 회차 등)가 먼저 확정했으면 상태가 달라져 있으므로 건너뛴다({@code false}). 그래서 한 번만 반영된다.
 * <p>
 * 잠그는 순서는 승인·취소와 같은 <b>orders → product(id 오름차순)</b>다. 상품 잠금은 {@link OrderStockService}가 맡는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentReconciliationStateService {

    private static final List<OrderStatus> PAYMENT_TARGET_STATUSES = List.of(OrderStatus.PAYING, OrderStatus.PAYMENT_UNKNOWN);
    private static final List<OrderStatus> CANCEL_TARGET_STATUSES = List.of(OrderStatus.CANCELING, OrderStatus.CANCEL_UNKNOWN);
    private static final List<PaymentCancelStatus> OPEN_CANCEL_STATUSES = List.of(PaymentCancelStatus.REQUESTED, PaymentCancelStatus.UNKNOWN);

    private final OrderRepository orderRepository;
    private final OrderStockService orderStockService;
    private final PaymentRepository paymentRepository;
    private final PaymentCancelRepository paymentCancelRepository;
    private final PaymentVirtualAccountRepository virtualAccountRepository;
    private final ApplicationEventPublisher eventPublisher;

    // ---- 대상 고르기 (락 없음) ----

    @Transactional(readOnly = true)
    public ReconcileBatch<PaymentReconcileTarget> findPaymentTargets(LocalDateTime before, long afterId, int size) {
        List<Long> ids = orderRepository.findIdsForBatch(PAYMENT_TARGET_STATUSES, before, afterId, Limit.of(size));
        Map<Long, Payment> payments = paymentRepository.findAllByOrderIdIn(ids).stream()
                .collect(Collectors.toMap(Payment::getOrderId, Function.identity()));

        List<PaymentReconcileTarget> targets = new ArrayList<>();
        for (Long id : ids) {
            Payment payment = payments.get(id);
            if (payment == null) {
                // 결제 시작은 주문 선점과 시도 기록을 한 트랜잭션으로 하므로 생길 수 없다.
                log.error("[승인 대사] 결제 시도 기록이 없는 진행 중 주문이다. 건너뛴다. orderId={}", id);
                continue;
            }
            targets.add(new PaymentReconcileTarget(id, payment.getPaymentKey(), payment.getAmount(),
                    payment.isCompensationFailed(), payment.getApprovedAmount()));
        }
        return new ReconcileBatch<>(targets, ids.size(), ids.isEmpty() ? null : ids.getLast());
    }

    @Transactional(readOnly = true)
    public ReconcileBatch<CancelReconcileTarget> findCancelTargets(LocalDateTime before, long afterId, int size) {
        List<Long> ids = orderRepository.findIdsForBatch(CANCEL_TARGET_STATUSES, before, afterId, Limit.of(size));
        Map<Long, Payment> payments = paymentRepository.findAllByOrderIdIn(ids).stream()
                .collect(Collectors.toMap(Payment::getOrderId, Function.identity()));
        Map<Long, PaymentCancel> attempts = paymentCancelRepository.findAllByOrderIdInAndStatusIn(ids, OPEN_CANCEL_STATUSES).stream()
                .collect(Collectors.toMap(PaymentCancel::getOrderId, Function.identity()));

        List<CancelReconcileTarget> targets = new ArrayList<>();
        for (Long id : ids) {
            Payment payment = payments.get(id);
            PaymentCancel attempt = attempts.get(id);
            if (payment == null || attempt == null) {
                // 취소 선점과 취소 시도 기록은 한 트랜잭션이라 생길 수 없다. 고른 뒤 다른 회차가 확정했으면 시도가 없을 수 있다.
                log.warn("[취소 대사] 결제 또는 미확정 취소 시도가 없다. 건너뛴다. orderId={}, payment={}, attempt={}",
                        id, payment != null, attempt != null);
                continue;
            }
            targets.add(new CancelReconcileTarget(id, attempt.getId(), payment.getPaymentKey()));
        }
        return new ReconcileBatch<>(targets, ids.size(), ids.isEmpty() ? null : ids.getLast());
    }

    // ---- 승인 대사 확정 ----

    /**
     * PG가 서버 금액 그대로 승인했다. PAID / APPROVED. 재고는 결제 시작에서 이미 차감했으므로 건드리지 않는다.
     *
     * @param method 조회 응답의 결제수단. 저장한 값과 다르면 응답을 따르고 {@code log.error}를 남긴다
     */
    @Transactional
    public boolean confirmPaid(Long orderId, PaymentMethod method, long approvedAmount) {
        Order order = findOrderForUpdate(orderId);
        Payment payment = findPayment(orderId);
        if (!order.isAwaitingPaymentReconciliation() || !payment.isAwaitingReconciliation()) {
            return skipped("승인 대사", order, payment.getStatus());
        }
        correctMethod(payment, method);
        order.confirmPaidByReconciliation();
        payment.confirmApprovedByReconciliation(approvedAmount);
        eventPublisher.publishEvent(new PaymentCompletedEvent(
                orderId, payment.getId(), payment.getPaymentKey(), payment.getAmount()));
        return true;
    }

    /**
     * 승인 응답을 놓친 사이 가상계좌가 발급됐다. WAITING_FOR_DEPOSIT / WAITING_FOR_DEPOSIT + 계좌 행. (5-4)
     * 재고는 선차감 그대로 쥔다. 돈이 들어온 것이 아니므로 결제 완료 이벤트는 내지 않는다.
     * {@code secret}은 승인 응답에만 있으므로 NULL로 남긴다. 이 주문의 웹훅은 비교 없이 대사 조회로 처리한다. (결정 9)
     *
     * @param method 조회 응답의 결제수단. 저장한 값과 다르면 응답을 따르고 {@code log.error}를 남긴다
     */
    @Transactional
    public boolean confirmWaitingForDeposit(Long orderId, PaymentMethod method, PgVirtualAccount issued) {
        Order order = findOrderForUpdate(orderId);
        Payment payment = findPayment(orderId);
        if (!order.isAwaitingPaymentReconciliation() || !payment.isAwaitingReconciliation()) {
            return skipped("승인 대사", order, payment.getStatus());
        }
        correctMethod(payment, method);
        order.confirmWaitingForDepositByReconciliation();
        payment.confirmWaitingForDepositByReconciliation();
        virtualAccountRepository.save(PaymentVirtualAccount.issue(
                payment.getId(), issued.bankCode(), issued.accountNumber(), issued.dueDate(), null));
        return true;
    }

    /** 돈이 나가지 않았거나 돌려줬다. FAILED / FAILED + 재고 복구. */
    @Transactional
    public boolean confirmFailed(Long orderId, ErrorCode failureCode, Long approvedAmount) {
        Order order = findOrderForUpdate(orderId);
        Payment payment = findPayment(orderId);
        if (!order.isAwaitingPaymentReconciliation() || !payment.isAwaitingReconciliation()) {
            return skipped("승인 대사", order, payment.getStatus());
        }
        order.confirmFailedByReconciliation();
        payment.confirmFailedByReconciliation(failureCode, approvedAmount);
        orderStockService.restore(order);
        return true;
    }

    /** 금액이 다른 승인을 다시 취소하려다 실패했다. PAYMENT_UNKNOWN / UNKNOWN + PAYMENT_CANCEL_FAILED로 두고 다음 회차에 다시 본다. */
    @Transactional
    public boolean keepUnknownAfterCancelFailure(Long orderId, long approvedAmount) {
        Order order = findOrderForUpdate(orderId);
        Payment payment = findPayment(orderId);
        if (!order.isAwaitingPaymentReconciliation() || !payment.isAwaitingReconciliation()) {
            return skipped("승인 대사", order, payment.getStatus());
        }
        order.keepPaymentUnknownByReconciliation();
        payment.keepUnknownAfterCancelFailure(approvedAmount);
        return true;
    }

    // ---- 입금 대사 (phase-05 5-4 6단계) ----

    /** 입금 대사 대상을 락 없이 고른다. 대상 조건은 {@link PaymentVirtualAccountRepository#findDepositTargetOrderIds}. */
    @Transactional(readOnly = true)
    public ReconcileBatch<DepositReconcileTarget> findDepositTargets(long afterId, LocalDateTime confirmBefore,
                                                                    LocalDateTime expireBefore, int size) {
        List<Long> ids = virtualAccountRepository.findDepositTargetOrderIds(afterId, confirmBefore, expireBefore, size);
        Map<Long, OrderStatus> statuses = orderRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(Order::getId, Order::getStatus));
        Map<Long, Payment> payments = paymentRepository.findAllByOrderIdIn(ids).stream()
                .collect(Collectors.toMap(Payment::getOrderId, Function.identity()));
        Map<Long, PaymentVirtualAccount> accounts = virtualAccountRepository.findAllByPaymentIdIn(
                        payments.values().stream().map(Payment::getId).toList()).stream()
                .collect(Collectors.toMap(PaymentVirtualAccount::getPaymentId, Function.identity()));

        List<DepositReconcileTarget> targets = new ArrayList<>();
        for (Long id : ids) {
            Payment payment = payments.get(id);
            PaymentVirtualAccount account = payment == null ? null : accounts.get(payment.getId());
            if (account == null || !statuses.containsKey(id)) {
                // 대상 쿼리가 계좌 행·결제·주문을 조인해서 고르므로 생길 수 없다.
                log.error("[입금 대사] 결제 또는 계좌 행이 없다. 건너뛴다. orderId={}", id);
                continue;
            }
            targets.add(new DepositReconcileTarget(id, statuses.get(id), payment.getPaymentKey(), payment.getAmount(),
                    account.getId(), account.getCheckRequestedAt(), account.getDepositSeenAt(), account.getDueDate()));
        }
        return new ReconcileBatch<>(targets, ids.size(), ids.isEmpty() ? null : ids.getLast());
    }

    /**
     * 조회가 DONE인데 아직 본 적이 없다. {@code deposit_seen_at}을 찍고 확정 대기를 시작한다. 주문 상태는 그대로다.
     * 주문 락을 잡지 않고 계좌 행의 컬럼만 바꾼다. (웹훅 기록과 같은 이유)
     */
    @Transactional
    public void markDepositSeen(DepositReconcileTarget target) {
        LocalDateTime now = LocalDateTime.now();
        virtualAccountRepository.markDepositSeen(target.virtualAccountId(), now);
        clearCheckRequested(target, now);
    }

    /** 조회가 WAITING_FOR_DEPOSIT이고 만료 판정 대상이 아니다. 입금을 봤던 기록을 지운다(입금 전이거나 은행이 입금을 취소함). */
    @Transactional
    public void resetDepositSeen(DepositReconcileTarget target) {
        LocalDateTime now = LocalDateTime.now();
        if (target.depositSeenAt() != null) {
            log.warn("[입금 대사] 입금을 봤던 주문이 다시 입금 대기다. 은행 입금 취소로 보고 확정 대기를 처음부터 다시 한다. orderId={}, 처음 본 시각={}",
                    target.orderId(), target.depositSeenAt());
            virtualAccountRepository.clearDepositSeen(target.virtualAccountId(), now);
        }
        clearCheckRequested(target, now);
    }

    /** 상태를 바꿀 일이 없다(확정 대기 중, 사람이 볼 건, PAID·FAILED 주문 확인). 웹훅 확인 요청만 지운다. */
    @Transactional
    public void clearCheckRequested(DepositReconcileTarget target) {
        clearCheckRequested(target, LocalDateTime.now());
    }

    /**
     * 입금 확정 대기를 지나도 DONE이다. 주문 PAID, Payment APPROVED(승인 금액 기록). 재고는 결제 시작에서 이미 차감했다.
     * 카드 대사의 PAID 확정과 같이 결제 완료 이벤트를 낸다.
     */
    @Transactional
    public boolean confirmDeposit(DepositReconcileTarget target, long depositedAmount) {
        Order order = findOrderForUpdate(target.orderId());
        Payment payment = findPayment(target.orderId());
        if (order.getStatus() != OrderStatus.WAITING_FOR_DEPOSIT || payment.getStatus() != PaymentStatus.WAITING_FOR_DEPOSIT) {
            return skipped("입금 대사", order, payment.getStatus());
        }
        order.confirmDeposit();
        payment.confirmDeposit(depositedAmount);
        clearCheckRequested(target, LocalDateTime.now());
        eventPublisher.publishEvent(new PaymentCompletedEvent(
                target.orderId(), payment.getId(), payment.getPaymentKey(), payment.getAmount()));
        return true;
    }

    /** 입금 기한이 지나도 입금이 없다. 주문·Payment FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 복구(orders → product id 오름차순). */
    @Transactional
    public boolean expireDeposit(DepositReconcileTarget target) {
        Order order = findOrderForUpdate(target.orderId());
        Payment payment = findPayment(target.orderId());
        if (order.getStatus() != OrderStatus.WAITING_FOR_DEPOSIT || payment.getStatus() != PaymentStatus.WAITING_FOR_DEPOSIT) {
            return skipped("입금 대사", order, payment.getStatus());
        }
        order.expireDeposit();
        payment.expireDeposit();
        orderStockService.restore(order);
        clearCheckRequested(target, LocalDateTime.now());
        return true;
    }

    private void clearCheckRequested(DepositReconcileTarget target, LocalDateTime now) {
        if (target.checkRequestedAt() == null) {
            return;
        }
        int cleared = virtualAccountRepository.clearCheckRequested(target.virtualAccountId(), target.checkRequestedAt(), now);
        if (cleared == 0) {
            log.info("[입금 대사] 조회하는 사이 새 웹훅이 왔다. 확인 요청을 남겨 다음 회차에 다시 본다. orderId={}", target.orderId());
        }
    }

    // ---- 취소 대사 확정 ----

    /** PG에서 취소됐다. 취소 시도 COMPLETED, 주문 CANCELED, 결제 CANCELED, 재고 복구. */
    @Transactional
    public boolean confirmCanceled(CancelReconcileTarget target) {
        Order order = findOrderForUpdate(target.orderId());
        PaymentCancel attempt = findAttempt(target.cancelId());
        if (!order.isAwaitingCancelReconciliation() || !attempt.isAwaitingReconciliation()) {
            return skipped("취소 대사", order, attempt.getStatus());
        }
        attempt.confirmCompletedByReconciliation();
        order.confirmCanceledByReconciliation();
        findPayment(target.orderId()).cancel();
        orderStockService.restore(order);
        return true;
    }

    /**
     * PG에서 취소되지 않았다. 취소 시도 FAILED(PAYMENT_CANCEL_NOT_APPLIED), 주문은 Payment 상태로 돌아간다
     * ({@code APPROVED}면 PAID, {@code WAITING_FOR_DEPOSIT}이면 WAITING_FOR_DEPOSIT, 5-4). 재고는 그대로.
     * 입금 전 취소 중에 고객이 입금했으면(조회 DONE, Payment WAITING_FOR_DEPOSIT) WAITING_FOR_DEPOSIT으로 돌아가고,
     * PAID 확정은 입금 대사가 확정 대기를 거쳐 한다. 웹훅 확인 요청은 계좌 행에 남아 있어 입금 대사 대상이 된다.
     */
    @Transactional
    public boolean confirmCancelNotApplied(CancelReconcileTarget target) {
        Order order = findOrderForUpdate(target.orderId());
        PaymentCancel attempt = findAttempt(target.cancelId());
        if (!order.isAwaitingCancelReconciliation() || !attempt.isAwaitingReconciliation()) {
            return skipped("취소 대사", order, attempt.getStatus());
        }
        attempt.confirmNotAppliedByReconciliation();
        if (findPayment(target.orderId()).returnsToWaitingForDepositWhenCancelFails()) {
            order.confirmCancelNotAppliedBeforeDepositByReconciliation();
        } else {
            order.confirmCancelNotAppliedByReconciliation();
        }
        return true;
    }

    /** PG 조회가 NOT_FOUND_PAYMENT다. 주문 CANCEL_REVIEW, 취소 시도 UNKNOWN. 결제·재고는 그대로. 사람이 확인한다. */
    @Transactional
    public boolean markCancelReview(CancelReconcileTarget target) {
        Order order = findOrderForUpdate(target.orderId());
        PaymentCancel attempt = findAttempt(target.cancelId());
        if (!order.isAwaitingCancelReconciliation() || !attempt.isAwaitingReconciliation()) {
            return skipped("취소 대사", order, attempt.getStatus());
        }
        attempt.keepUnknownForReview();
        order.markCancelReviewByReconciliation();
        return true;
    }

    /**
     * 사람이 원인을 고친 뒤 호출한다. 주문 CANCEL_REVIEW → CANCEL_UNKNOWN. 확정은 다음 대사의 PG 조회로 한다.
     * {@code updated_at}이 지금으로 바뀌므로 대사 기준 시간이 지난 뒤 다시 조회된다.
     */
    @Transactional
    public void reopenCancelReview(Long orderId) {
        findOrderForUpdate(orderId).reopenCancelReview();
        log.warn("[취소 대사] 취소 확인 필요 건을 다시 대사 대상으로 되돌렸다. orderId={}", orderId);
    }

    private boolean skipped(String job, Order order, Enum<?> attemptStatus) {
        log.info("[{}] 고른 뒤 다른 경로가 먼저 확정했다. 건너뛴다. orderId={}, 주문 상태={}, 시도 상태={}",
                job, order.getId(), order.getStatus(), attemptStatus);
        return false;
    }

    private Order findOrderForUpdate(Long orderId) {
        return orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    }

    /** 토스 조회 응답의 결제수단을 따른다. 요청과 달랐다면 프론트 버그이므로 결과는 그대로 처리하고 흔적만 남긴다. (.harness/decisions.md "결제수단 불일치 처리") */
    private void correctMethod(Payment payment, PaymentMethod actual) {
        PaymentMethod requested = payment.getMethod();
        if (payment.correctMethod(actual)) {
            log.error("[승인 대사] 결제수단 불일치. 토스 응답을 따른다. orderId={}, 요청={}, 토스 응답={}",
                    payment.getOrderId(), requested, actual);
        }
    }

    private Payment findPayment(Long orderId) {
        return paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("결제 시도 기록이 없는 주문입니다. orderId=" + orderId));
    }

    private PaymentCancel findAttempt(Long cancelId) {
        return paymentCancelRepository.findById(cancelId)
                .orElseThrow(() -> new IllegalStateException("취소 시도 기록이 없습니다. cancelId=" + cancelId));
    }
}
