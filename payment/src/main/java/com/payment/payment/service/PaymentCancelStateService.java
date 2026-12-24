package com.payment.payment.service;

import java.util.Optional;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentCancel;
import com.payment.payment.domain.PaymentCancelRepository;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.RefundReceiveAccount;
import com.payment.payment.dto.PaymentResponse;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 결제 취소 흐름에서 DB를 건드리는 짧은 트랜잭션들. 비관적 락 구현 하나만 둔다.
 * PG 호출은 여기에 넣지 않고 트랜잭션이 없는 {@code PaymentCancelFacade}가 메서드 사이에서 수행한다. (ARCHITECTURE 5-2)
 * <p>
 * 잠그는 순서는 승인({@link PessimisticLockPaymentStateService})과 같은 <b>orders → product(id 오름차순)</b>다. 상품 잠금은 {@link OrderStockService}가 맡는다.
 * 취소와 승인이 같은 상품을 동시에 건드려도 서로 반대 순서로 잠그지 않으므로 데드락이 나지 않는다.
 * <p>
 * 결과 반영 메서드는 모두 주문 락을 잡은 뒤 도메인 메서드의 상태 검사(CANCELING, REQUESTED)를 조건으로 전이한다.
 * 대사(4-4)와 늦게 도착한 반영이 겹쳐도 한쪽만 반영된다.
 */
@Service
@RequiredArgsConstructor
public class PaymentCancelStateService {

    private final OrderRepository orderRepository;
    private final OrderStockService orderStockService;
    private final PaymentRepository paymentRepository;
    private final PaymentCancelRepository paymentCancelRepository;
    private final PaymentCancelReplayer replayer;
    private final PaymentVirtualAccountRepository virtualAccountRepository;

    /**
     * 같은 키의 재전송이면 저장된 결과로 답하고, 아니면 PAID·WAITING_FOR_DEPOSIT → CANCELING으로 주문을 선점하고 취소 시도를 REQUESTED로 기록한다.
     * 선점에 성공한 요청만 PG 취소를 호출할 수 있다.
     * <p>
     * 입금 전 취소(WAITING_FOR_DEPOSIT)는 입금 확인 중이면 409로 거절한다. (5-4 결정 8)
     * 계좌 행은 잠그지 않고 읽는다. 웹훅이 주문 락 없이 찍기 때문에, 이 검사 직후 찍힌 확인 요청은 놓칠 수 있다.
     * 이 검사는 화면 편의용 1차 방어이고, 입금된 계좌의 취소는 토스가 환불 계좌 없이 거절하는 것에 기댄다(수동 E2E로 확인, virtual-account.md "알려진 한계").
     * 거절되면 주문은 WAITING_FOR_DEPOSIT으로 돌아가고 남은 확인 요청을 입금 대사가 처리한다.
     * <p>
     * 입금 후 취소(가상계좌 + PAID)는 환불 계좌가 없으면 PG를 부르지 않고 400으로 거절한다. 시도가 아니므로 기록하지 않는다. (5-4 결정 10 ①)
     * 결제수단과 결제 상태를 봐야 하므로 주문 락 뒤에 검사한다. 같은 키 재전송은 이 검사보다 먼저 저장된 결과로 답한다.
     */
    @Transactional
    public StartCancelResult startCanceling(StartCancelCommand command) {
        Optional<StartCancelResult> replayed = replayer.replayIfKeyExists(command);
        if (replayed.isPresent()) {
            return replayed.get();
        }

        Order order = findOrderForUpdate(command.orderId());
        if (order.getStatus() != OrderStatus.PAID && order.getStatus() != OrderStatus.WAITING_FOR_DEPOSIT) {
            return replayer.rejectNotPaid(order, command);
        }
        Payment payment = findPayment(order.getId());
        if (order.getStatus() == OrderStatus.WAITING_FOR_DEPOSIT && isDepositBeingChecked(payment)) {
            return replayer.rejectWhileDepositChecking(command);
        }
        boolean refundAccountRequired = payment.requiresRefundAccountToCancel();
        if (refundAccountRequired && command.refundReceiveAccount() == null) {
            return replayer.rejectWithoutRefundAccount(command);
        }

        order.startCanceling();
        PaymentCancel attempt = paymentCancelRepository.save(
                PaymentCancel.request(order.getId(), command.idempotencyKey(), command.reason()));
        // 필요 없는 취소(카드, 입금 전)에 온 환불 계좌는 토스에 보내지 않는다. 토스 문서: 다른 결제수단에는 쓰지 않는다. (5-4 결정 10 ②)
        RefundReceiveAccount refundAccount = refundAccountRequired ? command.refundReceiveAccount() : null;
        return new StartCancelResult.Proceed(
                new CancelTarget(attempt.getId(), order.getId(), payment.getPaymentKey(), refundAccount));
    }

    /**
     * 같은 키 INSERT가 UNIQUE 제약에 걸려 선점 트랜잭션이 롤백된 뒤 다시 답한다.
     * (키 조회와 주문 락 사이에 같은 키의 시도가 끝까지 진행돼 주문이 다시 PAID가 된 드문 경우)
     */
    @Transactional(readOnly = true)
    public Optional<StartCancelResult> replay(StartCancelCommand command) {
        return replayer.replayIfKeyExists(command);
    }

    /**
     * PG 취소 성공을 반영한다. 취소 시도 COMPLETED, 주문 CANCELED, 결제 CANCELED, 재고 복구를 한 트랜잭션으로 처리한다.
     * 입금 전 취소도 같다(결제 WAITING_FOR_DEPOSIT → CANCELED, 주문은 FAILED가 아니라 CANCELED). (5-4 결정 8)
     */
    @Transactional
    public PaymentResponse completeCancel(CancelTarget target) {
        Order order = findOrderForUpdate(target.orderId());
        PaymentCancel attempt = findAttempt(target.cancelId());
        Payment payment = findPayment(target.orderId());

        attempt.complete();
        order.markCanceled();
        payment.cancel();

        orderStockService.restore(order);

        return PaymentResponse.of(order, payment);
    }

    /**
     * 취소가 일어나지 않았음이 확정됐다. (PG 거절, 요청이 PG에 닿지 않음) 취소 시도 FAILED, 주문은 Payment 상태로 돌아간다.
     * Payment {@code APPROVED}면 {@code CANCELING → PAID}, {@code WAITING_FOR_DEPOSIT}이면 {@code CANCELING → WAITING_FOR_DEPOSIT}. (5-4)
     * 확정된 결과를 지우는 것이 아니라 진행 중인 취소 시도가 무산된 것이다. 시도는 기록으로 남는다.
     */
    @Transactional
    public void failCancel(CancelTarget target, ErrorCode failureCode) {
        Order order = findOrderForUpdate(target.orderId());
        findAttempt(target.cancelId()).fail(failureCode);
        if (findPayment(target.orderId()).returnsToWaitingForDepositWhenCancelFails()) {
            order.revertToWaitingForDeposit();
        } else {
            order.revertToPaid();
        }
    }

    /** PG 취소 응답을 놓쳤다. 취소 시도 UNKNOWN, 주문 CANCELING → CANCEL_UNKNOWN. 재고는 건드리지 않는다. (대사의 몫) */
    @Transactional
    public void markCancelUnknown(CancelTarget target) {
        Order order = findOrderForUpdate(target.orderId());
        findAttempt(target.cancelId()).markUnknown();
        order.markCancelUnknown();
    }

    private boolean isDepositBeingChecked(Payment payment) {
        if (payment.getStatus() != PaymentStatus.WAITING_FOR_DEPOSIT) {
            return false;
        }
        return virtualAccountRepository.findByPaymentId(payment.getId())
                .map(PaymentVirtualAccount::isDepositBeingChecked)
                .orElse(false);
    }

    private Order findOrderForUpdate(Long orderId) {
        return orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    }

    private PaymentCancel findAttempt(Long cancelId) {
        return paymentCancelRepository.findById(cancelId)
                .orElseThrow(() -> new IllegalStateException("취소 시도 기록이 없습니다. cancelId=" + cancelId));
    }

    private Payment findPayment(Long orderId) {
        return paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("결제 기록이 없는 주문입니다. orderId=" + orderId));
    }
}
