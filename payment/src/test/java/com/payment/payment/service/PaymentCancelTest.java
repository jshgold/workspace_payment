package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.PaymentCancel;
import com.payment.payment.domain.PaymentCancelDeclinedException;
import com.payment.payment.domain.PaymentCancelRepository;
import com.payment.payment.domain.PaymentCancelStatus;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.RefundReceiveAccount;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.facade.PaymentCancelFacade;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.product.domain.ProductStatus;
import com.payment.support.IntegrationTestSupport;
import com.payment.payment.domain.PaymentMethod;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 결제 취소(3-5, 4-3)를 실제 MySQL과 가짜 PG로 검증한다.
 * 승인은 {@link PaymentFacade}로 실제로 거쳐서 PAID 주문을 만든다. 테스트 메서드에 @Transactional을 붙이지 않는다.
 * 선점·반영 트랜잭션이 각각 실제로 커밋돼야 하기 때문이다.
 * <p>
 * 외부 연동 경우(test-convention 4절)마다 주문·결제·취소 시도·재고, 같은 키 재전송의 응답과 PG 호출 횟수를 본다.
 * "PG 성공 후 결과 반영 실패"는 반영 메서드만 실패시키고 나머지는 실제 빈에 위임하는 mock으로 본다. ({@code completeCancelFailureStaysCanceling}, 호출 순서는 {@code PaymentCancelFacadeTest})
 * <p>
 * 조건: 상품 가격 10,000원, 재고 5, 주문 수량 2 (승인 후 재고 3)
 */
@TestPropertySource(properties = "logging.level.org.hibernate.SQL=debug")
class PaymentCancelTest extends IntegrationTestSupport {

    private static final Logger log = LoggerFactory.getLogger(PaymentCancelTest.class);
    private static final long PRICE = 10_000L;
    private static final int THREAD_COUNT = 10;
    private static final String REASON = "단순 변심";

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;


    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentCancelRepository paymentCancelRepository;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService approveStateService;

    @Autowired
    private PaymentCancelStateService cancelStateService;

    private PaymentFacade approveFacade;
    private PaymentCancelFacade cancelFacade;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
        approveFacade = new PaymentFacade(approveStateService, fakePaymentClient);
        cancelFacade = new PaymentCancelFacade(cancelStateService, fakePaymentClient);
    }

    @AfterEach
    void cleanUp() {
        paymentCancelRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM payment_virtual_account");
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    // ---- 1. 성공 ----

    @Test
    @DisplayName("성공: PAID 주문을 취소하면 PG 취소 1번, 주문·결제 CANCELED, 취소 시도 COMPLETED, 재고는 주문 수량만큼 복구된다")
    void cancelSuccess() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        PaymentResponse approved = approve(order);
        assertThat(stock(product)).isEqualTo(3);

        // when
        PaymentResponse canceled = cancelFacade.cancel(order.getId(), "k1", REASON);

        // then
        assertThat(canceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(canceled.paymentStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.COMPLETED);
        assertThat(stock(product)).isEqualTo(5);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(fakePaymentClient.canceledTransactionIds()).containsExactly(approved.paymentKey());
    }

    @Test
    @DisplayName("성공 후 같은 키로 재전송하면 같은 결과를 받고, PG는 다시 호출되지 않으며 재고도 한 번만 복구된다")
    void resendAfterSuccessIsReplayed() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        PaymentResponse first = cancelFacade.cancel(order.getId(), "k1", REASON);

        // when
        PaymentResponse resent = cancelFacade.cancel(order.getId(), "k1", REASON);

        // then
        assertThat(resent).isEqualTo(first);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(attempts(order)).hasSize(1);
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @DisplayName("성공: PG가 첫 시도에 '이미 취소된 결제'라고 답해도 취소 성공으로 보고 CANCELED, 재고 복구한다")
    void alreadyCanceledByPgIsSuccess() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.willAlreadyCanceled();

        // when
        PaymentResponse canceled = cancelFacade.cancel(order.getId(), "k1", REASON);

        // then
        assertThat(canceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.COMPLETED);
        assertThat(stock(product)).isEqualTo(5);
    }

    // ---- 2. 명확한 거절 ----

    @Test
    @DisplayName("거절: PG가 취소를 거절하면 취소 시도 FAILED(PAYMENT_CANCEL_DECLINED), 주문 PAID, 결제 APPROVED, 재고는 그대로이고 같은 키 재전송은 같은 거절을 받으며 PG를 다시 부르지 않는다")
    void declined() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.willFailCancel();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(thrown).isInstanceOf(PaymentCancelDeclinedException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertFailedAttempt(order, ErrorCode.PAYMENT_CANCEL_DECLINED);
        assertThat(stock(product)).isEqualTo(3);
        // A7: 취소 시도는 토스 호출 전에 멱등키·사유와 함께 기록된다 (intent.md 4절 PaymentCancel)
        PaymentCancel attempt = attempts(order).getFirst();
        assertThat(attempt.getIdempotencyKey()).isEqualTo("k1");
        assertThat(attempt.getReason()).isEqualTo(REASON);
        assertThat(attempt.getOrderId()).isEqualTo(order.getId());

        // when: 같은 키 재전송
        Throwable resent = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_CANCEL_DECLINED);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("거절 후 새 키로 다시 취소하면 새 시도로 PG를 다시 호출하고, 성공하면 시도 기록은 FAILED, COMPLETED 두 건이 남는다")
    void newKeyAfterDeclineIsNewAttempt() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.willFailCancel();
        catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));
        fakePaymentClient.reset();

        // when
        PaymentResponse retried = cancelFacade.cancel(order.getId(), "k2", "재시도");

        // then
        assertThat(retried.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus)
                .containsExactly(PaymentCancelStatus.FAILED, PaymentCancelStatus.COMPLETED);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(stock(product)).isEqualTo(5);
    }

    // ---- 3. 요청이 PG에 닿지 않음 ----

    @Test
    @DisplayName("연결 실패: 취소 요청이 PG에 닿지 않으면 취소 시도 FAILED(PAYMENT_CANCEL_GATEWAY_ERROR), 주문 PAID, 재고 그대로이고 같은 키 재전송은 같은 실패를 받는다")
    void connectionFailed() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.willFailCancelConnection();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.PAYMENT_CANCEL_GATEWAY_ERROR);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertFailedAttempt(order, ErrorCode.PAYMENT_CANCEL_GATEWAY_ERROR);
        assertThat(stock(product)).isEqualTo(3);

        // when: 같은 키 재전송
        Throwable resent = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_CANCEL_GATEWAY_ERROR);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
    }

    // ---- 4. 결과 모름 ----

    @Test
    @DisplayName("결과 모름: PG 취소가 타임아웃되면 취소 시도 UNKNOWN, 주문 CANCEL_UNKNOWN, 결제 APPROVED, 재고는 복구하지 않고, 같은 키·새 키 재요청 모두 '처리 중'을 받으며 PG를 다시 부르지 않는다")
    void timeoutBecomesCancelUnknown() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.willTimeoutCancel();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.PAYMENT_CANCEL_UNKNOWN);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.UNKNOWN);
        assertThat(stock(product)).isEqualTo(3);

        // when: 같은 키 재전송, 새 키 요청
        Throwable sameKey = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));
        Throwable newKey = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k2", REASON));

        // then
        assertThat(errorCode(sameKey)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        assertThat(errorCode(newKey)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        assertThat(fakePaymentClient.cancelCallCount())
                .as("첫 호출 + 같은 PG 멱등키로 재시도 1번(4-5). 같은 키·새 키 재요청은 PG를 부르지 않는다")
                .isEqualTo(2);
        assertThat(attempts(order)).as("새 키 요청은 시도가 아니므로 기록하지 않는다").hasSize(1);
    }

    // ---- 멱등키·상태 판정 ----

    @Test
    @DisplayName("같은 키로 사유나 주문이 다른 요청이 오면 저장된 결과를 돌려주지 않고 IDEMPOTENCY_KEY_REUSED로 거절하며 PG를 부르지 않는다")
    void sameKeyDifferentContentIsRejected() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        Order otherOrder = saveOrder(product, 1);
        approve(order);
        approve(otherOrder);
        cancelFacade.cancel(order.getId(), "k1", REASON);

        // when
        Throwable differentReason = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", "배송 지연"));
        Throwable differentOrder = catchThrowable(() -> cancelFacade.cancel(otherOrder.getId(), "k1", REASON));

        // then
        assertThat(errorCode(differentReason)).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(errorCode(differentOrder)).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(orderStatus(otherOrder)).isEqualTo(OrderStatus.PAID);
        assertThat(attempts(otherOrder)).as("거절된 요청은 다른 주문에 취소 시도를 남기지 않는다").isEmpty();
        assertThat(attempts(order)).hasSize(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(stock(product)).as("재고 5 - 2 - 1 + 첫 취소 복구 2, 거절된 요청은 복구하지 않는다").isEqualTo(4);
    }

    @Test
    @DisplayName("이미 취소된 주문에 새 키로 취소하면 ORDER_ALREADY_CANCELED이고, PG는 다시 호출되지 않으며 시도도 기록하지 않는다")
    void newKeyOnCanceledOrder() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        cancelFacade.cancel(order.getId(), "k1", REASON);

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k2", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.ORDER_ALREADY_CANCELED);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(attempts(order)).hasSize(1);
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @DisplayName("결제되지 않은(PENDING) 주문은 ORDER_NOT_CANCELABLE이고 PG도 호출되지 않으며 시도도 기록하지 않는다")
    void cancelFailsWhenNotPaid() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.ORDER_NOT_CANCELABLE);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PENDING);
        assertThat(attempts(order)).isEmpty();
        assertThat(stock(product)).isEqualTo(5);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @EnumSource(value = OrderStatus.class,
            names = {"PAYING", "PAYMENT_UNKNOWN", "FAILED", "EXPIRED", "CANCELING", "CANCEL_UNKNOWN"})
    @DisplayName("PAID가 아닌 주문에 새 키로 취소하면: 결제 쪽 상태(PAYING·PAYMENT_UNKNOWN·FAILED·EXPIRED)는 ORDER_NOT_CANCELABLE, 취소 진행 중(CANCELING·CANCEL_UNKNOWN)은 PAYMENT_IN_PROGRESS. PG 취소 0번, 시도 기록 추가 없음, 상태·재고 그대로")
    void newKeyOnNonPaidOrderIsRejected(OrderStatus status) {
        // given: 상품 1 × 재고 5, 수량 2. 실제 흐름으로 주문을 해당 상태로 만든다
        Product product = saveProduct(5);
        Order order = orderIn(status, product);
        int attemptsBefore = attempts(order).size();
        int stockBefore = stock(product);
        fakePaymentClient.reset();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "new-key", REASON));

        // then
        ErrorCode expected = (status == OrderStatus.CANCELING || status == OrderStatus.CANCEL_UNKNOWN)
                ? ErrorCode.PAYMENT_IN_PROGRESS
                : ErrorCode.ORDER_NOT_CANCELABLE;
        assertThat(errorCode(thrown)).isEqualTo(expected);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
        assertThat(attempts(order)).as("상태가 바뀌지 않는 거절은 시도로 기록하지 않는다").hasSize(attemptsBefore);
        assertThat(orderStatus(order)).isEqualTo(status);
        assertThat(stock(product)).isEqualTo(stockBefore);
    }

    @Test
    @DisplayName("PG 취소는 성공했는데 결과 반영(completeCancel)이 실패하면 주문은 CANCELING, 취소 시도는 REQUESTED로 남아 대사 대상이 되고, 결제 APPROVED·재고 3 그대로, 같은 키 재전송은 '처리 중'을 받는다")
    void completeCancelFailureStaysCanceling() {
        // given: 상품 1 × 재고 5, 수량 2, 승인 후 재고 3. 반영 트랜잭션만 실패한다
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        PaymentCancelStateService failingComplete = mock(PaymentCancelStateService.class, delegatesTo(cancelStateService));
        doThrow(new IllegalStateException("취소 반영 실패 (테스트)")).when(failingComplete).completeCancel(any());
        PaymentCancelFacade facade = new PaymentCancelFacade(failingComplete, fakePaymentClient);

        // when
        Throwable first = catchThrowable(() -> facade.cancel(order.getId(), "k1", REASON));
        Throwable resent = catchThrowable(() -> facade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(first).isInstanceOf(IllegalStateException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELING);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.REQUESTED);
        assertThat(paymentStatus(order)).as("결제는 취소가 확정될 때 CANCELED가 된다").isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(product)).as("재고 복구는 취소 확정과 같은 트랜잭션이다").isEqualTo(3);
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        assertThat(fakePaymentClient.cancelCallCount()).as("재전송은 PG를 부르지 않는다").isEqualTo(1);
    }

    @Test
    @DisplayName("멱등키나 사유가 비어 있으면 트랜잭션 전에 거절하고 PG를 부르지 않는다")
    void blankInputIsRejected() {
        // when // then
        assertThatThrownBy(() -> cancelFacade.cancel(1L, " ", REASON)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cancelFacade.cancel(1L, "k1", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
    }

    @Test
    @DisplayName("품절이 된 상품의 주문을 취소하면 재고가 복구되고 상품은 판매중으로 돌아온다")
    void cancelRestoresSoldOutProduct() {
        // given
        Product product = saveProduct(2);
        Order order = saveOrder(product, 2);
        approve(order);
        assertThat(productStatus(product)).isEqualTo(ProductStatus.SOLD_OUT);

        // when
        cancelFacade.cancel(order.getId(), "k1", REASON);

        // then
        assertThat(stock(product)).isEqualTo(2);
        assertThat(productStatus(product)).isEqualTo(ProductStatus.ON_SALE);
    }

    // ---- 동시성 ----

    @Test
    @Tag("concurrency")
    @DisplayName("같은 주문을 서로 다른 키로 10번 동시에 취소하면 1번만 성공하고 PG 취소는 1번, 취소 시도 기록 1건, 재고는 한 번만 복구된다")
    void concurrentCancelsOfSameOrder() throws InterruptedException {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.delay(Duration.ofMillis(300));

        // when
        long start = System.nanoTime();
        List<Throwable> errors = runConcurrently(THREAD_COUNT,
                index -> () -> cancelFacade.cancel(order.getId(), "k" + index, REASON));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // then
        log.info("[취소] 다른 키 {}건 동시 → 성공 {}, 실패 {}, PG 취소 호출 {}, 최종 재고 {}, {}ms",
                THREAD_COUNT, THREAD_COUNT - errors.size(), errors.size(),
                fakePaymentClient.cancelCallCount(), stock(product), elapsedMs);
        assertThat(errors).as("진 요청은 '처리 중' 또는 '이미 취소됨'만 받아야 한다")
                .allSatisfy(e -> assertThat(errorCode(e)).isIn(ErrorCode.PAYMENT_IN_PROGRESS, ErrorCode.ORDER_ALREADY_CANCELED));
        assertThat(THREAD_COUNT - errors.size()).isEqualTo(1);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(attempts(order)).hasSize(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @Tag("concurrency")
    @DisplayName("같은 주문을 같은 키로 10번 동시에 취소해도 PG 취소는 1번, 취소 시도 기록 1건이고, 나머지는 '처리 중' 또는 같은 결과를 받는다")
    void concurrentCancelsWithSameKey() throws InterruptedException {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        approve(order);
        fakePaymentClient.delay(Duration.ofMillis(300));

        // when
        long start = System.nanoTime();
        List<Throwable> errors = runConcurrently(THREAD_COUNT, index -> () -> cancelFacade.cancel(order.getId(), "k1", REASON));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // then
        log.info("[취소] 같은 키 {}건 동시 → 성공(첫 요청 + replay) {}, 처리 중 {}, PG 취소 호출 {}, 최종 재고 {}, {}ms",
                THREAD_COUNT, THREAD_COUNT - errors.size(), errors.size(),
                fakePaymentClient.cancelCallCount(), stock(product), elapsedMs);
        assertThat(errors).allSatisfy(e -> assertThat(errorCode(e)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS));
        assertThat(THREAD_COUNT - errors.size()).isGreaterThanOrEqualTo(1);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(attempts(order)).hasSize(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @Tag("concurrency")
    @DisplayName("같은 상품에 대해 취소 5건과 승인 5건이 동시에 일어나도 데드락 없이 모두 성공하고 최종 재고가 정확하다")
    void concurrentCancelsAndApprovalsOnSameProduct() throws InterruptedException {
        // given: 재고 10, 이미 결제된 주문 5건(재고 5 남음)과 결제 대기 주문 5건
        Product product = saveProduct(10);
        List<Order> paidOrders = new ArrayList<>();
        List<Order> pendingOrders = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Order paid = saveOrder(product, 1);
            approve(paid);
            paidOrders.add(paid);
            pendingOrders.add(saveOrder(product, 1));
        }
        assertThat(stock(product)).isEqualTo(5);
        fakePaymentClient.delay(Duration.ofMillis(100));

        // when
        long start = System.nanoTime();
        List<Throwable> errors = runConcurrently(THREAD_COUNT, index -> index < 5
                ? () -> cancelFacade.cancel(paidOrders.get(index).getId(), "cancel-" + index, "취소")
                : () -> approve(pendingOrders.get(index - 5)));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // then: 5 + 취소 5 - 승인 5 = 5
        log.info("[비관적 락] 취소 5 + 승인 5 동시 → 실패 {}, 최종 재고 {}, {}ms", errors.size(), stock(product), elapsedMs);
        assertThat(errors).isEmpty();
        assertThat(stock(product)).isEqualTo(5);
        assertThat(paidOrders).allSatisfy(o -> assertThat(orderStatus(o)).isEqualTo(OrderStatus.CANCELED));
        assertThat(pendingOrders).allSatisfy(o -> assertThat(orderStatus(o)).isEqualTo(OrderStatus.PAID));
        // A6: 토스 취소는 취소 5건만, 토스 승인은 준비 5 + 동시 5 = 10번. 주문마다 취소 시도 1건
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(5);
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(10);
        assertThat(paidOrders).allSatisfy(o -> assertThat(attempts(o)).extracting(PaymentCancel::getStatus)
                .containsExactly(PaymentCancelStatus.COMPLETED));
        assertThat(pendingOrders).allSatisfy(o -> assertThat(attempts(o)).isEmpty());
    }

    @Test
    @Tag("concurrency")
    @DisplayName("재고 0인 상품에 취소 5건과 승인 5건이 동시에 들어와도 재고는 음수가 되지 않고, 동시 복구 5건이 유실 없이 반영돼 성공 승인 수 + 최종 재고 == 5이며, 진 승인은 STOCK_NOT_AVAILABLE이다")
    void concurrentCancelsAndApprovalsWhenStockIsZero() throws InterruptedException {
        // given: 상품 1 × 재고 5, 수량 1. 결제 대기 주문 5건을 먼저 만들고, 다른 주문 5건을 결제해 재고 0
        Product product = saveProduct(5);
        List<Order> pendingOrders = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            pendingOrders.add(saveOrder(product, 1));
        }
        List<Order> paidOrders = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Order paid = saveOrder(product, 1);
            approve(paid);
            paidOrders.add(paid);
        }
        assertThat(stock(product)).isZero();
        // 관찰(2026-11-29, 3회): 승인 성공 0, 최종 재고 5. 승인은 락 전 재고 조회에서 0을 보고 바로 거절되고,
        // 취소는 PG를 다녀온 뒤에 재고를 복구하므로 동시에 출발하면 승인이 먼저 진다. (PG 지연 0ms, 100ms 모두 같음)
        // 그래서 이 테스트가 실제로 지키는 것은 "같은 상품 행에 동시 복구 5건이 유실 없이 반영되는가"와 초과 판매 없음이다.
        // 락 없이 복구하면 갱신 유실로 최종 재고가 5보다 작아져 불변식에서 실패한다.

        // when
        long start = System.nanoTime();
        List<Throwable> errors = runConcurrently(THREAD_COUNT, index -> index < 5
                ? () -> cancelFacade.cancel(paidOrders.get(index).getId(), "cancel-" + index, "취소")
                : () -> approve(pendingOrders.get(index - 5)));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // then
        long approved = pendingOrders.stream().filter(o -> orderStatus(o) == OrderStatus.PAID).count();
        int finalStock = stock(product);
        log.info("[비관적 락] 재고 0에서 취소 5 + 승인 5 동시 → 승인 성공 {}, 실패 {}, 최종 재고 {}, {}ms",
                approved, errors.size(), finalStock, elapsedMs);
        assertThat(paidOrders).allSatisfy(o -> assertThat(orderStatus(o)).isEqualTo(OrderStatus.CANCELED));
        assertThat(errors).as("실패는 재고가 아직 돌아오지 않아 진 승인뿐이다")
                .allSatisfy(e -> assertThat(errorCode(e)).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE));
        assertThat(approved + errors.size()).isEqualTo(5);
        assertThat(finalStock).isGreaterThanOrEqualTo(0);
        assertThat(approved * 1 + finalStock).as("취소로 돌아온 재고 5 = 성공 승인 × 수량 + 최종 재고").isEqualTo(5);
    }

    // ---- 입금 전 취소 (phase-05 5-4 7단계) ----
    // 조건: 상품 1 × 재고 5, 수량 2, 가상계좌 발급 후 재고 3. 주문·결제 WAITING_FOR_DEPOSIT

    @Test
    @DisplayName("입금 전 취소 성공: WAITING_FOR_DEPOSIT 주문을 취소하면 PG 취소 1번, 주문 CANCELED, 결제 WAITING_FOR_DEPOSIT → CANCELED, 취소 시도 COMPLETED, 재고 5로 복구, 같은 키 재전송은 같은 결과이고 PG를 다시 부르지 않는다")
    void cancelBeforeDeposit() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        PaymentResponse issued = issueVirtualAccount(order);
        assertThat(stock(product)).isEqualTo(3);

        // when
        PaymentResponse canceled = cancelFacade.cancel(order.getId(), "k1", REASON);
        PaymentResponse resent = cancelFacade.cancel(order.getId(), "k1", REASON);

        // then
        assertThat(canceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(canceled.paymentStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.COMPLETED);
        assertThat(stock(product)).isEqualTo(5);
        assertThat(resent).isEqualTo(canceled);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(fakePaymentClient.canceledTransactionIds()).containsExactly(issued.paymentKey());
    }

    @Test
    @DisplayName("입금 전 취소 거절: PG가 거절하면 주문은 PAID가 아니라 WAITING_FOR_DEPOSIT으로 돌아가고(결제 상태로 복귀), 결제 WAITING_FOR_DEPOSIT, 취소 시도 FAILED(PAYMENT_CANCEL_DECLINED), 재고 3. 같은 키는 같은 거절, 새 키는 새 시도로 CANCELED")
    void cancelBeforeDepositDeclinedReturnsToWaiting() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        fakePaymentClient.willFailCancel();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(thrown).isInstanceOf(PaymentCancelDeclinedException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertFailedAttempt(order, ErrorCode.PAYMENT_CANCEL_DECLINED);
        assertThat(stock(product)).isEqualTo(3);

        // when: 같은 키 재전송, 새 키 재시도
        Throwable resent = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));
        fakePaymentClient.willCancel();
        PaymentResponse retried = cancelFacade.cancel(order.getId(), "k2", "재시도");

        // then
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_CANCEL_DECLINED);
        assertThat(retried.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(fakePaymentClient.cancelCallCount()).as("거절 1번 + 새 키 1번. 같은 키 재전송은 PG를 부르지 않는다").isEqualTo(2);
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @DisplayName("입금 전 취소 연결 실패: 요청이 PG에 닿지 않으면 주문 WAITING_FOR_DEPOSIT으로 돌아가고, 결제 WAITING_FOR_DEPOSIT, 취소 시도 FAILED(PAYMENT_CANCEL_GATEWAY_ERROR), 재고 3")
    void cancelBeforeDepositConnectionFailedReturnsToWaiting() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        fakePaymentClient.willFailCancelConnection();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.PAYMENT_CANCEL_GATEWAY_ERROR);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertFailedAttempt(order, ErrorCode.PAYMENT_CANCEL_GATEWAY_ERROR);
        assertThat(stock(product)).isEqualTo(3);
        assertThat(fakePaymentClient.cancelCallCount()).as("연결 실패는 결과가 확정된 것이라 다시 묻지 않는다").isEqualTo(1);

        // when: 같은 키 재전송 (A27)
        Throwable resent = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then: 저장된 실패를 돌려주고 토스를 다시 부르지 않는다
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_CANCEL_GATEWAY_ERROR);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(attempts(order)).hasSize(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
    }

    @Test
    @DisplayName("입금 전 취소에 토스가 '이미 취소된 결제'라고 답해도 취소 성공으로 본다: 우리 주문 CANCELED, 우리 Payment WAITING_FOR_DEPOSIT → CANCELED, 취소 시도 COMPLETED, 재고 5로 복구, 토스 취소 1번")
    void cancelBeforeDepositAlreadyCanceledByPgIsSuccess() {
        // given: 상품 1 × 재고 5, 수량 2, 가상계좌 발급 후 재고 3
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        fakePaymentClient.willAlreadyCanceled();

        // when
        PaymentResponse canceled = cancelFacade.cancel(order.getId(), "k1", REASON);

        // then: intent.md 5절 취소 요청 "ALREADY_CANCELED_PAYMENT·ALREADY_REFUND_PAYMENT이면 성공"
        assertThat(canceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(canceled.paymentStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.COMPLETED);
        assertThat(stock(product)).isEqualTo(5);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("입금 전 취소가 끝난(우리 주문 CANCELED) 주문에 새 키로 취소하면 ORDER_ALREADY_CANCELED이고, 토스 취소는 다시 부르지 않으며 시도 기록 1건·재고 5 그대로다")
    void newKeyAfterCancelBeforeDepositIsAlreadyCanceled() {
        // given: 상품 1 × 재고 5, 수량 2. 가상계좌 발급 후 입금 전 취소 완료
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        cancelFacade.cancel(order.getId(), "k1", REASON);

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k2", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.ORDER_ALREADY_CANCELED);
        assertThat(fakePaymentClient.cancelCallCount()).as("첫 취소 1번뿐").isEqualTo(1);
        assertThat(attempts(order)).as("상태가 바뀌지 않는 거절은 시도로 기록하지 않는다").hasSize(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(stock(product)).as("재고는 첫 취소에서 1번만 복구된다").isEqualTo(5);
    }

    @Test
    @DisplayName("입금 전 취소 결과 모름: 타임아웃이면 주문 CANCEL_UNKNOWN, 결제 WAITING_FOR_DEPOSIT, 취소 시도 UNKNOWN, 재고 3, 같은 키·새 키 모두 '처리 중'이고 PG를 다시 부르지 않는다")
    void cancelBeforeDepositTimeoutBecomesCancelUnknown() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        fakePaymentClient.willTimeoutCancel();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));
        Throwable sameKey = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));
        Throwable newKey = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k2", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.PAYMENT_CANCEL_UNKNOWN);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.UNKNOWN);
        assertThat(stock(product)).isEqualTo(3);
        assertThat(errorCode(sameKey)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        assertThat(errorCode(newKey)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        assertThat(fakePaymentClient.cancelCallCount()).as("첫 호출 + 같은 PG 멱등키로 재시도 1번(4-5)").isEqualTo(2);
    }

    @Test
    @DisplayName("입금 전 취소 반영 실패: PG 취소 성공 후 completeCancel이 실패하면 주문 CANCELING, 결제 WAITING_FOR_DEPOSIT, 취소 시도 REQUESTED, 재고 3으로 남아 대사 대상이 된다")
    void cancelBeforeDepositCompleteFailureStaysCanceling() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        PaymentCancelStateService failingComplete = mock(PaymentCancelStateService.class, delegatesTo(cancelStateService));
        doThrow(new IllegalStateException("취소 반영 실패 (테스트)")).when(failingComplete).completeCancel(any());
        PaymentCancelFacade facade = new PaymentCancelFacade(failingComplete, fakePaymentClient);

        // when
        Throwable thrown = catchThrowable(() -> facade.cancel(order.getId(), "k1", REASON));
        Throwable resent = catchThrowable(() -> facade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(thrown).isInstanceOf(IllegalStateException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELING);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.REQUESTED);
        assertThat(stock(product)).isEqualTo(3);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        // A28: 같은 키 재전송은 취소 시도 REQUESTED라 '처리 중'이고 토스를 다시 부르지 않는다
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        assertThat(fakePaymentClient.cancelCallCount()).as("재전송은 토스를 부르지 않는다").isEqualTo(1);
    }

    @ParameterizedTest(name = "[{index}] {0} 있음")
    @ValueSource(strings = {"check_requested_at", "deposit_seen_at"})
    @DisplayName("입금 확인 중(웹훅 확인 요청 또는 입금 대사가 DONE을 봄)인 WAITING_FOR_DEPOSIT 주문에 새 키로 취소하면 409 DEPOSIT_CHECK_IN_PROGRESS, PG 취소 0번, 시도 기록 없음, 주문·결제 WAITING_FOR_DEPOSIT, 재고 3 그대로")
    void cancelWhileDepositCheckingIsRejected(String column) {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        markVirtualAccount(order, column);

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.DEPOSIT_CHECK_IN_PROGRESS);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
        assertThat(attempts(order)).as("상태가 바뀌지 않는 거절은 시도로 기록하지 않는다").isEmpty();
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(stock(product)).isEqualTo(3);
    }

    @Test
    @DisplayName("입금 전 취소가 거절된 뒤 웹훅 확인 요청이 찍혀도, 같은 키 재전송은 409 입금 확인 중이 아니라 저장된 결과(PAYMENT_CANCEL_DECLINED)를 받는다. 재전송 판정이 상태 판정보다 먼저다")
    void sameKeyAfterDeclineIsReplayedEvenWhileDepositChecking() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        issueVirtualAccount(order);
        fakePaymentClient.willFailCancel();
        catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));
        markVirtualAccount(order, "check_requested_at");

        // when
        Throwable resent = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(resent)).isEqualTo(ErrorCode.PAYMENT_CANCEL_DECLINED);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(attempts(order)).hasSize(1);
    }

    // ---- 입금 후 취소 (phase-05 5-4 8단계, 결정 10) ----
    // 조건: 상품 1 × 재고 5, 수량 2, 가상계좌 입금 확정 후 재고 3. 우리 주문 PAID, 우리 Payment APPROVED(method=VIRTUAL_ACCOUNT)

    private static final RefundReceiveAccount REFUND_ACCOUNT = new RefundReceiveAccount("088", "12345678901234", "홍길동");

    @Test
    @DisplayName("입금 후 취소 성공: 환불 계좌를 담아 취소하면 토스 취소 1번에 환불 계좌가 그대로 넘어가고, 우리 주문 CANCELED, 우리 Payment APPROVED → CANCELED, 취소 시도 COMPLETED, 재고 5로 복구. 같은 키 재전송은 환불 계좌 없이 보내도 같은 결과이고 토스를 다시 부르지 않는다")
    void cancelAfterDepositWithRefundAccount() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        PaymentResponse issued = depositedVirtualAccount(order);

        // when
        PaymentResponse canceled = cancelFacade.cancel(order.getId(), "k1", REASON, REFUND_ACCOUNT);
        PaymentResponse resent = cancelFacade.cancel(order.getId(), "k1", REASON);

        // then
        assertThat(canceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(attempts(order)).extracting(PaymentCancel::getStatus).containsExactly(PaymentCancelStatus.COMPLETED);
        assertThat(stock(product)).isEqualTo(5);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(fakePaymentClient.canceledTransactionIds()).containsExactly(issued.paymentKey());
        assertThat(fakePaymentClient.cancelRefundAccounts()).containsExactly(Optional.of(REFUND_ACCOUNT));
        assertThat(resent).as("같은 키는 주문·사유만 비교한다. 환불 계좌는 저장하지 않으므로 비교하지 않는다").isEqualTo(canceled);
    }

    @Test
    @DisplayName("입금 후 취소에 환불 계좌가 없으면 400 REFUND_ACCOUNT_REQUIRED, 토스 취소 0번, 시도 기록 없음, 우리 주문 PAID·우리 Payment APPROVED, 재고 3 그대로. 이어서 환불 계좌를 담아 새 키로 보내면 취소된다")
    void cancelAfterDepositWithoutRefundAccountIsRejected() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        depositedVirtualAccount(order);

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.REFUND_ACCOUNT_REQUIRED);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
        assertThat(attempts(order)).as("토스를 부르지 않았고 주문 상태도 바뀌지 않았으므로 시도로 기록하지 않는다").isEmpty();
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(product)).isEqualTo(3);

        // when: 같은 키에 환불 계좌를 담아 다시 보냄 (기록이 없으므로 같은 키도 새 시도다)
        PaymentResponse retried = cancelFacade.cancel(order.getId(), "k1", REASON, REFUND_ACCOUNT);

        // then
        assertThat(retried.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(fakePaymentClient.cancelRefundAccounts()).containsExactly(Optional.of(REFUND_ACCOUNT));
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @DisplayName("입금 후 취소를 토스가 거절하면(예: 환불 계좌 검증 실패) 우리 주문 PAID로 돌아가고 우리 Payment APPROVED, 취소 시도 FAILED(PAYMENT_CANCEL_DECLINED), 재고 3. 새 키로 고친 계좌를 보내면 취소된다")
    void cancelAfterDepositDeclinedReturnsToPaid() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        depositedVirtualAccount(order);
        fakePaymentClient.willFailCancel();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON, REFUND_ACCOUNT));

        // then
        assertThat(thrown).isInstanceOf(PaymentCancelDeclinedException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertFailedAttempt(order, ErrorCode.PAYMENT_CANCEL_DECLINED);
        assertThat(stock(product)).isEqualTo(3);

        // when: 새 키로 다시
        fakePaymentClient.willCancel();
        RefundReceiveAccount fixed = new RefundReceiveAccount("004", "98765432109876", "홍길동");
        PaymentResponse retried = cancelFacade.cancel(order.getId(), "k2", "재시도", fixed);

        // then
        assertThat(retried.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(fakePaymentClient.cancelRefundAccounts()).containsExactly(Optional.of(REFUND_ACCOUNT), Optional.of(fixed));
    }

    @Test
    @DisplayName("입금 후 취소 결과 모름: 같은 PG 멱등키로 다시 물을 때도 같은 환불 계좌를 보낸다. 우리 주문 CANCEL_UNKNOWN, 우리 Payment APPROVED, 재고 3")
    void cancelAfterDepositTimeoutResendsSameRefundAccount() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product, 2);
        depositedVirtualAccount(order);
        fakePaymentClient.willTimeoutCancel();

        // when
        Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "k1", REASON, REFUND_ACCOUNT));

        // then
        assertThat(errorCode(thrown)).isEqualTo(ErrorCode.PAYMENT_CANCEL_UNKNOWN);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThat(paymentStatus(order)).isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(product)).isEqualTo(3);
        assertThat(fakePaymentClient.cancelRefundAccounts()).as("첫 호출 + 같은 PG 멱등키 재시도 1번(4-5)")
                .containsExactly(Optional.of(REFUND_ACCOUNT), Optional.of(REFUND_ACCOUNT));
    }

    @Test
    @DisplayName("환불 계좌가 필요 없는 취소(카드 PAID, 가상계좌 입금 전)에 환불 계좌가 와도 거절하지 않고 토스에 보내지 않는다. 둘 다 CANCELED")
    void refundAccountIsNotSentWhenNotRequired() {
        // given
        Product product = saveProduct(10);
        Order card = saveOrder(product, 2);
        approve(card);
        Order beforeDeposit = saveOrder(product, 2);
        issueVirtualAccount(beforeDeposit);

        // when
        PaymentResponse cardCanceled = cancelFacade.cancel(card.getId(), "k1", REASON, REFUND_ACCOUNT);
        PaymentResponse beforeDepositCanceled = cancelFacade.cancel(beforeDeposit.getId(), "k2", REASON, REFUND_ACCOUNT);

        // then
        assertThat(cardCanceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(beforeDepositCanceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(fakePaymentClient.cancelRefundAccounts()).containsExactly(Optional.empty(), Optional.empty());
    }

    /**
     * 가상계좌 발급 후 입금 확정까지 만든다. 발급은 실제 흐름으로, 입금 확정은 입금 대사가 부르는 도메인 메서드(confirmDeposit)로 한다.
     * 입금 대사를 실제로 돌리려면 확정 대기 5분을 기다려야 해서, 그 흐름은 {@code DepositReconciliationTest}가 맡는다.
     */
    private PaymentResponse depositedVirtualAccount(Order order) {
        PaymentResponse issued = issueVirtualAccount(order);
        transactionTemplate.executeWithoutResult(status -> {
            Order found = orderRepository.findByIdForUpdate(order.getId()).orElseThrow();
            found.confirmDeposit();
            paymentRepository.findByOrderId(order.getId()).orElseThrow().confirmDeposit(order.getTotalPrice());
        });
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(order)).as("준비 확인").isEqualTo(PaymentStatus.APPROVED);
        return issued;
    }

    /** 가상계좌 발급까지 실제 흐름으로 진행한다. 준비가 끝나면 가짜 PG를 초기화해 호출 횟수는 취소가 부른 것만 센다. */
    private PaymentResponse issueVirtualAccount(Order order) {
        fakePaymentClient.willIssueVirtualAccount();
        PaymentResponse issued = approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(issued.orderStatus()).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        fakePaymentClient.reset();
        return issued;
    }

    /** 입금 확인 표시(웹훅 확인 요청 또는 입금 대사가 DONE을 본 시각)를 찍는다. */
    private void markVirtualAccount(Order order, String column) {
        Long paymentId = paymentRepository.findByOrderId(order.getId()).orElseThrow().getId();
        int updated = jdbcTemplate.update("UPDATE payment_virtual_account SET " + column + " = NOW(6) WHERE payment_id = ?", paymentId);
        assertThat(updated).as("준비 확인").isEqualTo(1);
    }

    /** 실제 흐름으로 주문을 원하는 상태로 만든다. (상품 1 × 수량 2) */
    private Order orderIn(OrderStatus status, Product product) {
        Order order = saveOrder(product, 2);
        switch (status) {
            case PAYING -> approveStateService.startPaying(new StartPayingCommand(
                    order.getId(), "key-" + order.getId(), order.getTotalPrice(), "payment-key-" + order.getId(), PaymentMethod.CARD));
            case PAYMENT_UNKNOWN -> {
                fakePaymentClient.willTimeout();
                catchThrowable(() -> approve(order));
            }
            case FAILED -> {
                fakePaymentClient.willDecline("한도 초과");
                catchThrowable(() -> approve(order));
            }
            case EXPIRED -> {
                Order found = orderRepository.findById(order.getId()).orElseThrow();
                found.expire();
                orderRepository.save(found);
            }
            case CANCELING -> {
                approve(order);
                cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "first-key", REASON));
            }
            case CANCEL_UNKNOWN -> {
                approve(order);
                fakePaymentClient.willTimeoutCancel();
                catchThrowable(() -> cancelFacade.cancel(order.getId(), "first-key", REASON));
            }
            default -> throw new IllegalArgumentException("준비하지 않는 상태: " + status);
        }
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(status);
        return order;
    }

    /** 주문마다 다른 멱등키와 paymentKey로 결제한다. (실제로도 결제창 인증마다 paymentKey가 다르다) */
    private PaymentResponse approve(Order order) {
        return approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.CARD);
    }

    /** 모든 스레드를 동시에 출발시켜, 실패한 작업의 예외만 모아 돌려준다. */
    private List<Throwable> runConcurrently(int count, java.util.function.IntFunction<Callable<?>> taskFor)
            throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(count);
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();

        for (int i = 0; i < count; i++) {
            Callable<?> task = taskFor.apply(i);
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    task.call();
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    done.countDown();
                }
            });
        }
        ready.await();
        start.countDown();
        done.await();
        executor.shutdown();
        return List.copyOf(errors);
    }

    private void assertFailedAttempt(Order order, ErrorCode failureCode) {
        List<PaymentCancel> attempts = attempts(order);
        assertThat(attempts).as("실패한 취소 시도도 기록으로 남아야 한다").hasSize(1);
        assertThat(attempts.getFirst().getStatus()).isEqualTo(PaymentCancelStatus.FAILED);
        assertThat(attempts.getFirst().getFailureCode()).isEqualTo(failureCode.name());
    }

    private static ErrorCode errorCode(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).getErrorCode();
    }

    private List<PaymentCancel> attempts(Order order) {
        return paymentCancelRepository.findAllByOrderIdOrderByIdAsc(order.getId());
    }

    private Product saveProduct(int stock) {
        return productRepository.save(Product.create("키보드", PRICE, stock));
    }

    private Order saveOrder(Product product, int quantity) {
        return orderRepository.save(Order.create(100L, List.of(new OrderLine(product, quantity))));
    }

    private int stock(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStock();
    }

    private ProductStatus productStatus(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStatus();
    }

    private OrderStatus orderStatus(Order order) {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }

    private PaymentStatus paymentStatus(Order order) {
        return paymentRepository.findByOrderId(order.getId()).orElseThrow().getStatus();
    }
}
