package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentNotifier;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.domain.PgPaymentStatus;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.facade.PaymentReconciliationFacade;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;
import com.payment.payment.domain.PaymentMethod;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 결제 완료 이벤트(3-6)를 실제 MySQL로 검증한다. 후처리(PaymentNotifier)만 목으로 바꿔 호출 여부와 스레드를 본다.
 * 테스트 메서드에 @Transactional을 붙이지 않는다. 커밋돼야 AFTER_COMMIT 리스너가 실행되기 때문이다.
 */
class PaymentCompletedEventTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;

    @MockitoBean
    private PaymentNotifier paymentNotifier;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService pessimisticStateService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private PaymentReconciliationFacade reconciliationFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
    }

    @AfterEach
    void cleanUp() {
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @Test
    @DisplayName("결제가 커밋되면 결제 완료 후처리가 정확히 1번, 호출 스레드와 다른 전용 스레드에서 실행된다")
    void handledAfterCommitOnAsyncThread() {
        // given
        AtomicReference<String> handlerThread = new AtomicReference<>();
        doAnswer(invocation -> {
            handlerThread.set(Thread.currentThread().getName());
            return null;
        }).when(paymentNotifier).notifyPaid(any());
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);

        // when
        PaymentResponse response = approve(order);

        // then
        ArgumentCaptor<PaymentCompletedEvent> captor = ArgumentCaptor.forClass(PaymentCompletedEvent.class);
        verify(paymentNotifier, timeout(2000).times(1)).notifyPaid(captor.capture());
        assertThat(captor.getValue()).isEqualTo(new PaymentCompletedEvent(
                order.getId(), response.paymentId(), response.paymentKey(), 2 * PRICE));
        assertThat(handlerThread.get())
                .isNotEqualTo(Thread.currentThread().getName())
                .startsWith("payment-event-");
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(product)).as("결제 시작에서 2개 차감, PAID 전이는 재고를 건드리지 않는다").isEqualTo(3);
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("결과 반영(complete) 트랜잭션이 이벤트 발행 뒤 롤백되면 후처리는 실행되지 않고, 주문은 PAYING, 결제 시도는 REQUESTED 그대로다")
    void notHandledWhenTransactionRollsBack() {
        // given: 재고 차감이 startPaying으로 옮겨져 complete가 재고 부족으로 실패하는 경로는 없다.
        // 그래서 바깥 트랜잭션에 참여시킨 뒤 롤백 표시를 해, "발행은 됐지만 커밋되지 않은" 상황을 직접 만든다.
        Product product = saveProduct(5);
        Order order = saveOrder(product, 3);
        pessimisticStateService.startPaying(command(order));

        // when
        transactionTemplate.executeWithoutResult(status -> {
            pessimisticStateService.complete(order.getId(), PgApproveResult.done("payment-key-" + order.getId(), 3 * PRICE, PaymentMethod.CARD));
            status.setRollbackOnly();
        });

        // then
        verify(paymentNotifier, after(500).never()).notifyPaid(any());
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAYING);
        assertThat(paymentRepository.findByOrderId(order.getId()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.REQUESTED);
        assertThat(paymentRepository.findByOrderId(order.getId()).orElseThrow().getApprovedAmount())
                .as("롤백된 complete의 승인 금액이 남지 않는다").isNull();
        assertThat(stock(product)).as("PAYING 동안은 결제 시작에서 차감한 재고를 쥐고 있다").isEqualTo(2);
    }

    @Test
    @DisplayName("결제 시점에 재고가 모자라면 PG를 부르지 않고 실패로 기록되며, 결제 완료 후처리는 실행되지 않는다")
    void notHandledWhenStockShortage() {
        // given: 주문 생성 시점에는 재고가 충분했지만, 결제 전에 재고가 줄어든 상황
        Product product = saveProduct(5);
        Order order = saveOrder(product, 3);
        drainStock(product, 4);

        // when // then
        assertThatThrownBy(() -> approve(order))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE));
        verify(paymentNotifier, after(500).never()).notifyPaid(any());
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.FAILED);
        assertThat(paymentRepository.findByOrderId(order.getId()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.FAILED);
        assertThat(fakePaymentClient.approveCallCount()).as("PG 승인은 호출되지 않는다").isZero();
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
    }

    @Test
    @DisplayName("승인 타임아웃으로 PAYMENT_UNKNOWN인 주문(상품 1 × 재고 5, 수량 2)을 6분 뒤 대사가 PG 조회 DONE 20,000원으로 PAID 확정하면, 결제 완료 후처리가 정확히 1번 실행된다")
    void handledWhenReconciliationConfirmsPaid() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        fakePaymentClient.willTimeout();
        catchThrowable(() -> approve(order));
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusMinutes(6), order.getId());
        fakePaymentClient.reset();
        fakePaymentClient.willLookup(PgPaymentStatus.DONE, 2 * PRICE);

        // when
        reconciliationFacade.reconcilePayments();

        // then
        ArgumentCaptor<PaymentCompletedEvent> captor = ArgumentCaptor.forClass(PaymentCompletedEvent.class);
        verify(paymentNotifier, timeout(2000).times(1)).notifyPaid(captor.capture());
        assertThat(captor.getValue().orderId()).isEqualTo(order.getId());
        assertThat(captor.getValue().amount()).isEqualTo(2 * PRICE);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(product)).as("대사의 PAID 전이는 재고를 건드리지 않는다").isEqualTo(3);
    }

    @Test
    @DisplayName("이미 PAID인 주문의 complete가 중복 호출돼도 후처리는 1번만 실행된다")
    void duplicateCompleteDoesNotPublishTwice() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 1);
        pessimisticStateService.startPaying(command(order));
        PgApproveResult approveResult = PgApproveResult.done("payment-key-" + order.getId(), PRICE, PaymentMethod.CARD);

        // when
        pessimisticStateService.complete(order.getId(), approveResult);
        pessimisticStateService.complete(order.getId(), approveResult);

        // then
        verify(paymentNotifier, timeout(2000).times(1)).notifyPaid(any());
        verify(paymentNotifier, after(500).times(1)).notifyPaid(any());
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(product)).as("두 번째 complete도 재고를 건드리지 않는다").isEqualTo(4);
    }

    private PaymentResponse approve(Order order) {
        return new PaymentFacade(pessimisticStateService, fakePaymentClient).approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.CARD);
    }

    private StartPayingCommand command(Order order) {
        return new StartPayingCommand(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.CARD);
    }

    private Product saveProduct(int stock) {
        return productRepository.save(Product.create("키보드", PRICE, stock));
    }

    private Order saveOrder(Product product, int quantity) {
        return orderRepository.save(Order.create(100L, List.of(new OrderLine(product, quantity))));
    }

    private OrderStatus orderStatus(Order order) {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }

    private PaymentStatus paymentStatus(Order order) {
        return paymentRepository.findByOrderId(order.getId()).orElseThrow().getStatus();
    }

    private int stock(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStock();
    }

    private void drainStock(Product product, int quantity) {
        Product found = productRepository.findById(product.getId()).orElseThrow();
        found.decreaseStock(quantity);
        productRepository.save(found);
    }
}
