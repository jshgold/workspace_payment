package com.payment.payment.service;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.domain.PgVirtualAccount;
import com.payment.payment.dto.PaymentResponse;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.product.domain.ProductStockSnapshot;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * [비관적 락 구현] phase-02 결론(비관적 락 기본)에 따라 {@code PaymentFacade}에 주입되는 구현체다.
 * (원자적 쿼리 구현은 phase-05 5-1에서 제거해 구현체가 하나뿐이다)
 * <p>
 * 주문과 상품 행을 {@code SELECT ... FOR UPDATE}로 잠그고 도메인 메서드로 상태를 바꾼다.
 * <p>
 * 잠그는 순서는 항상 <b>orders → product(id 오름차순)</b>다. 다른 경로(결제 취소 등)도 같은 순서를 지켜야 데드락이 나지 않는다.
 * 재고는 PG 호출 전({@code startPaying})에 차감하고, 결제가 실패로 확정되면 {@code fail}에서 복구한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PessimisticLockPaymentStateService implements PaymentStateService {

    private final OrderRepository orderRepository;
    private final ProductRepository productRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentVirtualAccountRepository virtualAccountRepository;
    private final OrderStockService orderStockService;
    private final PaymentReplayer replayer;
    private final ApplicationEventPublisher eventPublisher;

    @Override
    @Transactional
    public StartPayingResult startPaying(StartPayingCommand command) {
        Optional<StartPayingResult> replayed = replayer.replayIfKeyExists(command.idempotencyKey(), command.orderId(), command.requestedAmount());
        if (replayed.isPresent()) {
            return replayed.get();
        }

        Order order = findOrderForUpdate(command.orderId());
        if (order.getStatus() != OrderStatus.PENDING) {
            return replayer.rejectNotPending(order, command.idempotencyKey(), command.requestedAmount());
        }

        // 클라이언트가 보낸 금액은 믿지 않는다. 정상 흐름에서는 다를 수 없으므로 시도로 기록하고 주문을 끝낸다.
        if (order.getTotalPrice() != command.requestedAmount()) {
            log.warn("결제 요청 금액 불일치. orderId={}, 서버 금액={}, 요청 금액={}",
                    order.getId(), order.getTotalPrice(), command.requestedAmount());
            return rejectBeforePaying(order, command, ErrorCode.PAYMENT_REQUEST_AMOUNT_MISMATCH);
        }

        // 락 전 재고 조회: 확실히 안 되면 상품 행 락 줄에 서지 않고 실패를 기록한다.
        // 품절 폭주 때 진 요청이 락을 쥔 채 실패 기록·커밋을 하며 커넥션을 붙잡던 것을 막는다.
        // (docs/troubleshooting/payment-precheck-stock.md)
        if (isSurelyOutOfStock(order)) {
            return rejectBeforePaying(order, command, ErrorCode.STOCK_NOT_AVAILABLE);
        }

        // 통과했어도 스냅샷은 낡았을 수 있으므로 락을 잡은 뒤 최신 값으로 다시 판정한다.
        // 모든 상품 행을 id 오름차순으로 잠그고 → 전부 검사하고 → 전부 충분할 때만 전부 차감한다.
        // 거절은 롤백이 아니라 실패 기록 후 커밋이므로, 일부를 차감한 뒤 거절하면 그 재고가 샌다. (intent.md 5절)
        Map<Long, Product> products = orderStockService.lockProducts(order);
        boolean allAvailable = order.getItems().stream()
                .allMatch(item -> products.get(item.getProductId()).canDecreaseStock(item.getQuantity()));
        if (!allAvailable) {
            return rejectBeforePaying(order, command, ErrorCode.STOCK_NOT_AVAILABLE);
        }

        order.getItems().forEach(item -> products.get(item.getProductId()).decreaseStock(item.getQuantity()));
        order.startPaying();
        paymentRepository.save(Payment.request(
                order.getId(), command.idempotencyKey(), command.paymentKey(), order.getTotalPrice(), command.method()));
        return new StartPayingResult.Proceed(
                new PaymentTarget(order.getId(), order.getOrderNo(), order.getTotalPrice()));
    }

    @Override
    @Transactional
    public PaymentResponse complete(Long orderId, PgApproveResult approveResult) {
        Order order = findOrderForUpdate(orderId);
        Payment payment = findPayment(orderId);
        // 이미 처리된 주문(중복 반영)은 예외가 아니라 정상 반환으로 걸러낸다. 호출자가 PG 취소를 하지 않도록.
        if (order.getStatus() == OrderStatus.PAID) {
            return PaymentResponse.of(order, payment);
        }

        correctMethod(payment, approveResult);
        order.markPaid();
        payment.approve(approveResult.approvedAmount());

        // 처리는 커밋 뒤(AFTER_COMMIT)라서, 이 트랜잭션이 롤백되면 이벤트는 버려진다.
        eventPublisher.publishEvent(new PaymentCompletedEvent(
                orderId, payment.getId(), payment.getPaymentKey(), payment.getAmount()));
        return PaymentResponse.of(order, payment);
    }

    @Override
    @Transactional
    public PaymentResponse issueVirtualAccount(Long orderId, PgApproveResult approveResult) {
        Order order = findOrderForUpdate(orderId);
        Payment payment = findPayment(orderId);
        // 이미 반영된 주문(중복 반영)은 complete와 같이 예외가 아니라 정상 반환으로 걸러낸다.
        if (order.getStatus() == OrderStatus.WAITING_FOR_DEPOSIT) {
            return PaymentResponse.of(order, payment, virtualAccountRepository.findByPaymentId(payment.getId()).orElse(null));
        }

        // 입금 대기는 가상계좌만 될 수 있으므로, 프론트가 결제수단을 잘못 보냈으면 전이 전에 토스 응답으로 고친다.
        correctMethod(payment, approveResult);
        order.markWaitingForDeposit();
        payment.markWaitingForDeposit();
        PgVirtualAccount issued = approveResult.virtualAccount();
        PaymentVirtualAccount virtualAccount = virtualAccountRepository.save(PaymentVirtualAccount.issue(
                payment.getId(), issued.bankCode(), issued.accountNumber(), issued.dueDate(), issued.secret()));
        return PaymentResponse.of(order, payment, virtualAccount);
    }

    /** 잠그는 순서는 startPaying과 같이 orders → product(id 오름차순)다. */
    @Override
    @Transactional
    public void fail(Long orderId, ErrorCode failureCode, Long approvedAmount) {
        Order order = findOrderForUpdate(orderId);
        order.markFailed();
        findPayment(orderId).fail(failureCode, approvedAmount);
        orderStockService.restore(order);
    }

    @Override
    @Transactional
    public void markUnknown(Long orderId, ErrorCode reason, Long approvedAmount) {
        findOrderForUpdate(orderId).markPaymentUnknown();
        findPayment(orderId).markUnknown(reason, approvedAmount);
    }

    private StartPayingResult rejectBeforePaying(Order order, StartPayingCommand command, ErrorCode reason) {
        order.rejectBeforePaying();
        paymentRepository.save(Payment.rejected(
                order.getId(), command.idempotencyKey(), command.paymentKey(), order.getTotalPrice(), command.method(),
                reason));
        return new StartPayingResult.Rejected(reason);
    }

    /**
     * 락 없이 한 번에 읽은 값으로 "확실히 차감할 수 없는 항목이 하나라도 있음"만 판정한다. (IN 조회 한 번)
     * 없는 상품은 여기서 판정하지 않고 락 조회({@link OrderStockService#lockProducts})의 PRODUCT_NOT_FOUND로 넘긴다.
     * 스냅샷이 낡아 실제로는 재고가 복구됐는데 거절하는 경우는 감수한다. (문서 5-2)
     */
    private boolean isSurelyOutOfStock(Order order) {
        Map<Long, ProductStockSnapshot> snapshots = productRepository.findStockSnapshots(
                order.getItems().stream().map(item -> item.getProductId()).toList()).stream()
                .collect(Collectors.toMap(ProductStockSnapshot::id, Function.identity()));
        return order.getItems().stream().anyMatch(item -> {
            ProductStockSnapshot snapshot = snapshots.get(item.getProductId());
            return snapshot != null && !snapshot.canDecreaseStock(item.getQuantity());
        });
    }


    /** 토스 응답의 결제수단을 따른다. 요청과 달랐다면 프론트 버그이므로 결과는 그대로 처리하고 흔적만 남긴다. */
    private void correctMethod(Payment payment, PgApproveResult approveResult) {
        PaymentMethod requested = payment.getMethod();
        if (payment.correctMethod(approveResult.method())) {
            log.error("결제수단 불일치. 토스 응답을 따른다. orderId={}, 요청={}, 토스 응답={}",
                    payment.getOrderId(), requested, approveResult.method());
        }
    }

    private Payment findPayment(Long orderId) {
        return paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("결제 시도 기록이 없는 주문입니다. orderId=" + orderId));
    }

    private Order findOrderForUpdate(Long orderId) {
        return orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
    }
}
