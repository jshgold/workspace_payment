package com.payment.payment.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentClient;
import com.payment.payment.domain.PaymentTimeoutException;
import com.payment.payment.domain.PgApproveRequest;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.domain.PgCancelResult;
import com.payment.payment.domain.RefundReceiveAccount;
import com.payment.payment.domain.PgPaymentLookup;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PgPaymentStatus;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.dto.ReconciliationRoundResult;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.payment.service.PaymentCancelStateService;
import com.payment.payment.service.PaymentReconciliationStateService;
import com.payment.payment.service.PessimisticLockPaymentStateService;
import com.payment.payment.service.ReconciliationProperties;
import com.payment.payment.service.StartCancelCommand;
import com.payment.payment.service.StartPayingCommand;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.PgVirtualAccount;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * phase-04 4-4 대사의 재현 테스트. <b>구현 후의 올바른 동작</b>을 기대한다.
 * 구현 전에는 실패하는 것이 정상이고, 결과는 {@code docs/evidence/before-reconciliation.md}에 남긴다.
 * <p>
 * 조건: 상품 가격 10,000원, 재고 5, 주문 수량 2 (서버 금액 20,000원, 결제 시작 후 재고 3). 가짜 PG.
 * 대상 상태는 실제 흐름(PaymentFacade, 상태 서비스)으로 만들고, 시간 경과는 {@code updated_at}을 과거로 옮겨 만든다.
 * 준비가 끝나면 가짜 PG를 초기화해 호출 횟수는 대사가 부른 것만 센다.
 */
class PaymentReconciliationTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;
    private static final int STOCK = 5;
    private static final int QUANTITY = 2;
    private static final long SERVER_AMOUNT = PRICE * QUANTITY;

    /** 대사 기준 5분(decisions.md)을 넘긴 시간 */
    private static final int AGED_MINUTES = 6;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService approveStateService;

    @Autowired
    private PaymentCancelStateService cancelStateService;

    @Autowired
    private PaymentReconciliationFacade reconciliationFacade;

    @Autowired
    private PaymentReconciliationStateService reconciliationStateService;

    @Autowired
    private ReconciliationProperties reconciliationProperties;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PaymentVirtualAccountRepository virtualAccountRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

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
        jdbcTemplate.execute("DELETE FROM payment_cancel");
        jdbcTemplate.execute("DELETE FROM payment_virtual_account");
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @Nested
    @DisplayName("승인 대사")
    class ReconcilePayments {

        @Test
        @DisplayName("R1 — 상품 1 × 재고 5, 수량 2, 승인 타임아웃으로 PAYMENT_UNKNOWN 6분 경과, PG 조회 DONE 20,000원 → 주문 PAID, 결제 APPROVED, 재고 3 유지, 승인 재요청 없음")
        void unknownApprovedBecomesPaid() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(stock(product)).as("선차감이므로 PAID 확정에서 재고를 건드리지 않는다").isEqualTo(3);
            assertThat(fakePaymentClient.approveCallCount()).as("대사는 조회만 한다").isZero();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(payment(order).getApprovedAmount()).as("우리 Payment 승인 금액은 토스 조회 금액(= 서버 금액)").isEqualTo(SERVER_AMOUNT);
            assertThat(payment(order).getFailureCode()).isNull();
        }

        @Test
        @DisplayName("R2 — PAYMENT_UNKNOWN 6분 경과, PG 조회 ABORTED → 주문 FAILED, 결제 FAILED, 재고 5로 복구")
        void unknownAbortedBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.ABORTED, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment(order).getFailureCode()).isEqualTo(ErrorCode.PAYMENT_NOT_APPROVED.name());
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.approveCallCount()).isZero();
        }

        @Test
        @DisplayName("R3 — PAYING 6분 경과 주문과 1분 경과 주문, PG 조회 DONE 20,000원 → 6분 주문만 PAID, 1분 주문은 대상이 아니라 PAYING 그대로이고 조회도 1번")
        void onlyAgedPayingIsReconciled() {
            // given
            Product product = saveProduct(10);
            Order aged = payingOrder(product);
            age(aged, AGED_MINUTES);
            Order recent = payingOrder(product);
            age(recent, 1);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(aged)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(aged).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(orderStatus(recent)).as("응답을 기다리는 중일 수 있는 결제는 건드리지 않는다").isEqualTo(OrderStatus.PAYING);
            assertThat(payment(recent).getStatus()).isEqualTo(PaymentStatus.REQUESTED);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(stock(product)).as("두 주문 모두 선차감 상태 그대로").isEqualTo(10 - QUANTITY * 2);
        }

        @Test
        @DisplayName("R17 — 서버 중단 추정: PAYING 6분 경과(결제 REQUESTED), PG 조회 ABORTED → 주문 FAILED, 결제 FAILED + PAYMENT_NOT_APPROVED, 재고 5로 복구, 승인·취소 재요청 없음")
        void agedPayingAbortedBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = payingOrder(product);
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.ABORTED, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment(order).getFailureCode()).isEqualTo(ErrorCode.PAYMENT_NOT_APPROVED.name());
            assertThat(stock(product)).as("결제 시작에서 차감한 재고를 FAILED 전이에서 돌려준다").isEqualTo(STOCK);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("R18 — 서버 중단 추정: 결제 시작 커밋 직후 서버가 죽어 우리 주문 PAYING 6분 경과(우리 Payment REQUESTED), 토스 조회 NOT_FOUND_PAYMENT(토스에 승인 요청이 닿지 않음) → 우리 주문 FAILED, 우리 Payment FAILED + PAYMENT_NOT_APPROVED, 재고 5로 복구, 확정 1건, 토스 승인·취소 0번")
        void agedPayingNotFoundBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = payingOrder(product);
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookupNotFound();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.PAYMENT_NOT_APPROVED.name());
            assertThat(payment.getApprovedAmount()).as("승인되지 않았으므로 승인 금액 없음").isNull();
            assertThat(stock(product)).as("결제 시작에서 차감한 재고를 FAILED 전이에서 돌려준다").isEqualTo(STOCK);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(fakePaymentClient.approveCallCount()).as("대사는 승인 요청을 다시 보내지 않는다").isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("R4 —PAYMENT_UNKNOWN 6분 경과, PG 조회 NOT_FOUND_PAYMENT → 결제 쪽 장애로 보고 주문 FAILED, 결제 FAILED, 재고 5로 복구")
        void unknownNotFoundBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willLookupNotFound();

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment(order).getFailureCode()).isEqualTo(ErrorCode.PAYMENT_NOT_APPROVED.name());
            assertThat(stock(product)).isEqualTo(STOCK);
        }

        @Test
        @DisplayName("R5 — PAYMENT_UNKNOWN 6분 경과, PG 조회 타임아웃 → 아무것도 바꾸지 않음 (주문 PAYMENT_UNKNOWN, 결제 UNKNOWN, 재고 3), 다음 회차에 다시 조회")
        void lookupTimeoutChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willTimeoutLookup();

            // when
            ReconciliationRoundResult first = reconciliationFacade.reconcilePayments();
            int lookupsAfterFirst = fakePaymentClient.lookupCallCount();
            // 조회 실패는 DB에 아무것도 쓰지 않아 updated_at이 그대로(6분 전)이므로 age 없이 다음 회차 대상이다
            ReconciliationRoundResult second = reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(lookupsAfterFirst).isEqualTo(1);
            assertThat(first.pgFailures()).isEqualTo(1);
            assertThat(second.targets()).as("두 번째 회차에도 대상이다").isEqualTo(1);
            assertThat(second.pgFailures()).isEqualTo(1);
            assertThat(fakePaymentClient.lookupCallCount()).as("두 번째 회차에서 다시 조회한다").isEqualTo(2);
        }

        @Test
        @DisplayName("R6 — 보상 취소 실패 건(UNKNOWN + PAYMENT_CANCEL_FAILED) 6분 경과, PG 조회 DONE 15,000원(서버 20,000원과 다름) → 다시 취소 1번, 주문 FAILED, 결제 FAILED + PAYMENT_AMOUNT_MISMATCH, 재고 5")
        void cancelFailedWithDifferentAmountIsCanceledAgain() {
            // given
            Product product = saveProduct();
            Order order = compensationFailedOrder(product, 15_000L);
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, 15_000L);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(fakePaymentClient.cancelCallCount()).as("받기로 한 금액이 아니므로 돌려준다").isEqualTo(1);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH.name());
            assertThat(stock(product)).isEqualTo(STOCK);
        }

        @Test
        @DisplayName("R7 — 보상 취소 실패 건 6분 경과, PG 조회 CANCELED(앞선 보상 취소가 실제로는 성공) → 다시 취소하지 않고 주문 FAILED, 결제 FAILED, 재고 5")
        void cancelFailedButActuallyCanceledBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = compensationFailedOrder(product, 15_000L);
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, 15_000L);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(payment(order).getFailureCode()).as("원래 보상하려던 이유(승인 금액 15,000 ≠ 서버 20,000)를 되살린다")
                    .isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH.name());
        }

        @Test
        @DisplayName("R8 — 보상 취소 실패 건(반영 실패로 보상하려던 건) 6분 경과, PG 조회 DONE 20,000원(서버 금액과 같음) → 정상 결제이므로 다시 취소하지 않고 주문 PAID, 결제 APPROVED, 재고 3")
        void cancelFailedWithSameAmountBecomesPaid() {
            // given: 반영 실패로 보상 취소하려다 실패한 건. 승인 금액은 서버 금액과 같다.
            // 2026-11-26부터 반영 실패는 보상 취소하지 않으므로 새로 생기지 않는다. 그 전에 남은 건을 대사가 처리하는지 본다.
            Product product = saveProduct();
            Order order = compensationFailedOrder(product, 15_000L);
            jdbcTemplate.update("UPDATE payment SET approved_amount = ? WHERE order_id = ?", SERVER_AMOUNT, order.getId());
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(stock(product)).isEqualTo(3);
        }

        @ParameterizedTest(name = "R9 — PG 조회 {0}")
        @EnumSource(value = PgPaymentStatus.class, names = {"EXPIRED", "READY", "IN_PROGRESS"})
        @DisplayName("R9 — PAYMENT_UNKNOWN 6분 경과, PG 조회 EXPIRED / READY / IN_PROGRESS(승인 안 됨) → 주문 FAILED, 결제 FAILED + PAYMENT_NOT_APPROVED, 재고 5로 복구, 승인 재요청 없음")
        void unknownNotApprovedBecomesFailed(PgPaymentStatus lookupStatus) {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willLookup(lookupStatus, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.PAYMENT_NOT_APPROVED.name());
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.approveCallCount()).as("대사는 승인 요청을 다시 보내지 않는다").isZero();
        }

        @Test
        @DisplayName("R10 — 보상 취소 실패 건 6분 경과, PG 조회 DONE 15,000원(서버 20,000원과 다름), 다시 취소도 타임아웃 → 다시 취소 1번, 주문 PAYMENT_UNKNOWN, 결제 UNKNOWN + PAYMENT_CANCEL_FAILED, 승인 금액 15,000 유지, 재고 3 (다음 회차에 다시 봄)")
        void cancelAgainFailsKeepsUnknown() {
            // given
            Product product = saveProduct();
            Order order = compensationFailedOrder(product, 15_000L);
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, 15_000L);
            fakePaymentClient.willTimeoutCancel();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.PAYMENT_CANCEL_FAILED.name());
            assertThat(payment.getApprovedAmount()).isEqualTo(15_000L);
            assertThat(stock(product)).as("돈이 묶였는지 모르므로 재고를 돌려주지 않는다").isEqualTo(3);
            assertThat(result.pgFailures()).as("재취소 실패는 PG 실패로 센다").isEqualTo(1);
        }

        @ParameterizedTest(name = "R11 — PG 조회 {0}")
        @EnumSource(value = PgPaymentStatus.class, names = {"PARTIAL_CANCELED"})
        @DisplayName("R11 — PAYMENT_UNKNOWN 6분 경과, PG 조회 PARTIAL_CANCELED(부분 취소가 없어 생길 수 없음) → 회차는 예외 없이 끝나고 아무것도 바꾸지 않음 (주문 PAYMENT_UNKNOWN, 결제 UNKNOWN, 재고 3). WAITING_FOR_DEPOSIT은 5-4부터 VA1~VA5")
        void unexpectedLookupStatusChangesNothing(PgPaymentStatus lookupStatus) {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willLookup(lookupStatus, SERVER_AMOUNT);

            // when
            ReconciliationRoundResult[] result = new ReconciliationRoundResult[1];
            Throwable thrown = catchThrowable(() -> result[0] = reconciliationFacade.reconcilePayments());

            // then
            assertThat(thrown).isNull();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
            assertThat(result[0].skipped()).isEqualTo(1);
            assertThat(result[0].pgFailures()).as("다시 조회해도 같은 응답이라 PG 실패로 세지 않는다").isZero();
        }

        @Test
        @DisplayName("R13 — PG가 20,000원 그대로 승인했는데 반영 실패 → 보상 취소 없이 PAYMENT_UNKNOWN / UNKNOWN(failure_code 없음, 승인 금액 20,000), 6분 경과, PG 조회 DONE 20,000원 → 주문 PAID, 결제 APPROVED, failure_code 없음, 재고 3, PG 취소 0번")
        void applyFailedUnknownBecomesPaid() {
            // given: PaymentFacade가 반영 실패 때 남기는 기록을 같은 메서드로 만든다
            Product product = saveProduct();
            Order order = payingOrder(product);
            approveStateService.markUnknown(order.getId(), null, SERVER_AMOUNT);
            age(order, AGED_MINUTES);
            assertThat(payment(order).getStatus()).as("준비 확인").isEqualTo(PaymentStatus.UNKNOWN);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(payment.getFailureCode()).isNull();
            assertThat(stock(product)).as("선차감 그대로").isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).as("고객이 동의한 결제를 되돌리지 않는다").isZero();
            assertThat(fakePaymentClient.approveCallCount()).isZero();
        }

        @Test
        @DisplayName("R15 — 승인 타임아웃으로 PAYMENT_UNKNOWN 6분 경과, PG 조회 ABORTED로 대사가 FAILED 확정 → 같은 멱등키로 다시 승인 요청하면 409 PAYMENT_NOT_APPROVED, PG 승인 0번")
        void sameKeyAfterReconciledFailureGetsNotApproved() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.ABORTED, SERVER_AMOUNT);
            reconciliationFacade.reconcilePayments();
            fakePaymentClient.reset();

            // when
            Throwable thrown = catchThrowable(() -> approve(order));

            // then
            assertThat(thrown).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_NOT_APPROVED));
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(orderStatus(order)).as("재요청이 최종 상태를 바꾸지 않는다").isEqualTo(OrderStatus.FAILED);
            assertThat(stock(product)).as("재요청이 재고를 다시 건드리지 않는다").isEqualTo(STOCK);
            assertThat(paymentRepository.count()).as("재요청이 결제 시도를 추가하지 않는다").isEqualTo(1);
        }

        @Test
        @DisplayName("R14 — 상품 1 × 재고 10, PAYMENT_UNKNOWN 6분 경과 주문 4개, PG 조회가 모두 거절(일반 404 NOT_FOUND) → 회차가 멈추지 않고 4개 모두 조회, 4개 모두 건너뜀(PG 실패 0), 상태·재고 그대로")
        void rejectedLookupIsSkippedWithoutStoppingRound() {
            // given
            Product product = saveProduct(10);
            Order[] orders = {paymentUnknownOrder(product), paymentUnknownOrder(product),
                    paymentUnknownOrder(product), paymentUnknownOrder(product)};
            fakePaymentClient.willRejectLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(fakePaymentClient.lookupCallCount()).as("거절은 연속 실패에 세지 않으므로 4번째도 조회한다").isEqualTo(4);
            assertThat(result.skipped()).isEqualTo(4);
            assertThat(result.pgFailures()).isZero();
            for (Order order : orders) {
                assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
                assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
            }
            assertThat(stock(product)).isEqualTo(10 - QUANTITY * 4);
        }

        @Test
        @DisplayName("R12 — 상품 1 × 재고 10, PAYMENT_UNKNOWN 6분 경과 주문 4개, PG 조회 계속 타임아웃 → 3번 연속 실패에서 회차 중단: PG 조회 3번, 남은 대상 있음, 4개 모두 PAYMENT_UNKNOWN, 재고 2")
        void stopsRoundAfterConsecutiveLookupFailures() {
            // given
            Product product = saveProduct(10);
            Order o1 = paymentUnknownOrder(product);
            Order o2 = paymentUnknownOrder(product);
            Order o3 = paymentUnknownOrder(product);
            Order o4 = paymentUnknownOrder(product);
            fakePaymentClient.willTimeoutLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(fakePaymentClient.lookupCallCount()).as("4번째 주문은 조회하지 않는다").isEqualTo(3);
            assertThat(result.targets()).isEqualTo(3);
            assertThat(result.pgFailures()).isEqualTo(3);
            assertThat(result.hasMore()).isTrue();
            for (Order order : new Order[]{o1, o2, o3, o4}) {
                assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
            }
            assertThat(stock(product)).isEqualTo(10 - QUANTITY * 4);
        }

        @Test
        @DisplayName("R16 — 상품 1 × 재고 10, PAYMENT_UNKNOWN 6분 경과 주문 5개, PG 조회 순서대로 타임아웃·타임아웃·DONE 20,000원·타임아웃·타임아웃 → 성공이 연속 실패를 끊으므로 회차가 멈추지 않고 5개 모두 조회: PAID 1개, 나머지 4개 PAYMENT_UNKNOWN, PG 실패 4건, 재고 0")
        void successResetsConsecutiveFailureCount() {
            // given: 실패가 모두 4번이라, 누적으로 세면 4번째 조회 뒤 멈춘다
            Product product = saveProduct(10);
            List<Order> orders = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                orders.add(paymentUnknownOrder(product));
            }
            AtomicInteger lookups = new AtomicInteger();
            PaymentReconciliationFacade facade = new PaymentReconciliationFacade(reconciliationStateService,
                    lookupInOrder(lookups, false, false, true, false, false), reconciliationProperties);

            // when
            ReconciliationRoundResult result = facade.reconcilePayments();

            // then
            assertThat(lookups).as("회차 중단 없이 5개 모두 조회한다").hasValue(5);
            assertThat(result.targets()).isEqualTo(5);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(result.pgFailures()).isEqualTo(4);
            assertThat(orders.stream().filter(o -> orderStatus(o) == OrderStatus.PAID).count()).isEqualTo(1);
            assertThat(orders.stream().filter(o -> orderStatus(o) == OrderStatus.PAYMENT_UNKNOWN).count())
                    .as("일시 실패 건은 바꾸지 않고 다음 회차로 넘긴다").isEqualTo(4);
            assertThat(stock(product)).as("PAID·결과 모름 모두 재고를 쥔다").isZero();
        }
    }

    @Nested
    @DisplayName("승인 대사 — 가상계좌 발급 (phase-05 5-4)")
    class ReconcileVirtualAccountIssue {

        @Test
        @DisplayName("VA1 — 상품 1 × 재고 5, 수량 2, 가상계좌 승인 타임아웃으로 PAYMENT_UNKNOWN 6분 경과, PG 조회 WAITING_FOR_DEPOSIT 20,000원 + 계좌 → 주문·결제 WAITING_FOR_DEPOSIT, 계좌 행 1개(은행·계좌번호·기한은 조회 값, secret NULL), 재고 3 유지, 승인·취소 재요청 없음")
        void unknownVirtualAccountBecomesWaitingForDeposit() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment.getFailureCode()).isNull();
            assertThat(payment.getApprovedAmount()).as("가상계좌의 승인 금액은 입금 확정 때 채운다").isNull();
            PaymentVirtualAccount account = virtualAccount(payment);
            assertThat(account.getBankCode()).isEqualTo(LOOKUP_ACCOUNT.bankCode());
            assertThat(account.getAccountNumber()).isEqualTo(LOOKUP_ACCOUNT.accountNumber());
            assertThat(account.getDueDate()).isEqualTo(LOOKUP_ACCOUNT.dueDate());
            assertThat(account.getSecret()).as("secret은 승인 응답에만 있다").isNull();
            assertThat(stock(product)).as("입금 대기 동안 재고를 쥔다").isEqualTo(3);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("VA2 — 서버 중단 추정: 가상계좌 PAYING 6분 경과(결제 REQUESTED), PG 조회 WAITING_FOR_DEPOSIT 20,000원 + 계좌 → 주문·결제 WAITING_FOR_DEPOSIT, 계좌 행 생성(secret NULL), 재고 3")
        void agedPayingVirtualAccountBecomesWaitingForDeposit() {
            // given
            Product product = saveProduct();
            Order order = payingOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(virtualAccount(payment(order)).getSecret()).isNull();
            assertThat(stock(product)).isEqualTo(3);
            PaymentVirtualAccount account = virtualAccount(payment(order));
            assertThat(account.getBankCode()).isEqualTo(LOOKUP_ACCOUNT.bankCode());
            assertThat(account.getAccountNumber()).isEqualTo(LOOKUP_ACCOUNT.accountNumber());
            assertThat(account.getDueDate()).isEqualTo(LOOKUP_ACCOUNT.dueDate());
            assertThat(payment(order).getApprovedAmount()).as("가상계좌의 승인 금액은 입금 확정 때 채운다").isNull();
            assertThat(payment(order).getFailureCode()).isNull();
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("VA3 — 요청 결제수단 CARD로 PAYMENT_UNKNOWN 6분 경과, PG 조회 WAITING_FOR_DEPOSIT + 결제수단 가상계좌 → 결제수단을 VIRTUAL_ACCOUNT로 고치고 주문·결제 WAITING_FOR_DEPOSIT, 계좌 행 생성")
        void methodIsCorrectedByLookup() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.CARD);
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));

            // when
            reconciliationFacade.reconcilePayments();

            // then
            Payment payment = payment(order);
            assertThat(payment.getMethod()).as("실제로 처리된 결제수단은 토스가 안다").isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(virtualAccountCount(payment)).isEqualTo(1);
            PaymentVirtualAccount account = virtualAccount(payment);
            assertThat(account.getBankCode()).isEqualTo(LOOKUP_ACCOUNT.bankCode());
            assertThat(account.getAccountNumber()).isEqualTo(LOOKUP_ACCOUNT.accountNumber());
            assertThat(account.getDueDate()).isEqualTo(LOOKUP_ACCOUNT.dueDate());
            assertThat(account.getSecret()).isNull();
            assertThat(payment.getApprovedAmount()).isNull();
            assertThat(payment.getFailureCode()).isNull();
            assertThat(stock(product)).as("입금 대기 동안 재고를 쥔다").isEqualTo(3);
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("VA4 — 가상계좌 PAYMENT_UNKNOWN 6분 경과, PG 조회 WAITING_FOR_DEPOSIT인데 계좌 정보 없음 → 바꾸지 않음(주문 PAYMENT_UNKNOWN, 결제 UNKNOWN, 계좌 행 없음, 재고 3), 건너뜀 1·PG 실패 0")
        void incompleteAccountChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            fakePaymentClient.willLookup(new PgPaymentLookup(
                    PgPaymentStatus.WAITING_FOR_DEPOSIT, SERVER_AMOUNT, PaymentMethod.VIRTUAL_ACCOUNT, null));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
            assertThat(virtualAccountCount(payment)).isZero();
            assertThat(stock(product)).isEqualTo(3);
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.pgFailures()).as("다시 조회해도 같은 응답이라 회차를 멈추게 하지 않는다").isZero();
        }

        @Test
        @DisplayName("VA6 — 요청 결제수단 VIRTUAL_ACCOUNT로 PAYMENT_UNKNOWN 6분 경과, PG 조회 DONE 20,000원 + 결제수단 카드 → 결제수단을 CARD로 고치고 주문 PAID, 결제 APPROVED, 계좌 행 없음, 재고 3")
        void methodIsCorrectedWhenLookupIsDone() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            fakePaymentClient.willLookup(new PgPaymentLookup(
                    PgPaymentStatus.DONE, SERVER_AMOUNT, PaymentMethod.CARD, null));

            // when
            reconciliationFacade.reconcilePayments();

            // then
            Payment payment = payment(order);
            assertThat(payment.getMethod()).as("실제로 처리된 결제수단은 토스가 안다").isEqualTo(PaymentMethod.CARD);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(virtualAccountCount(payment)).isZero();
            assertThat(stock(product)).isEqualTo(3);
            assertThat(payment.getApprovedAmount()).isEqualTo(SERVER_AMOUNT);
            assertThat(payment.getFailureCode()).isNull();
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("VA7 — 가상계좌 승인 타임아웃으로 우리 주문 PAYMENT_UNKNOWN 6분 경과, 토스 조회 WAITING_FOR_DEPOSIT + 계좌로 대사가 우리 주문 WAITING_FOR_DEPOSIT 확정 → 같은 멱등키로 승인 재요청하면 토스 승인 0번, 응답은 우리 주문·Payment WAITING_FOR_DEPOSIT + 대사가 저장한 계좌(은행·계좌번호·기한), Payment 1건, 재고 3")
        void sameKeyAfterReconciledIssueReturnsSameAccount() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));
            reconciliationFacade.reconcilePayments();
            assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            fakePaymentClient.reset();

            // when
            PaymentResponse replayed = approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                    "payment-key-" + order.getId(), PaymentMethod.VIRTUAL_ACCOUNT);

            // then
            assertThat(fakePaymentClient.approveCallCount()).as("같은 키 재요청은 토스를 부르지 않는다").isZero();
            assertThat(replayed.orderStatus()).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(replayed.paymentStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(replayed.virtualAccount()).isNotNull();
            assertThat(replayed.virtualAccount().bankCode()).isEqualTo(LOOKUP_ACCOUNT.bankCode());
            assertThat(replayed.virtualAccount().accountNumber()).isEqualTo(LOOKUP_ACCOUNT.accountNumber());
            assertThat(replayed.virtualAccount().dueDate()).isEqualTo(LOOKUP_ACCOUNT.dueDate());
            assertThat(paymentRepository.count()).as("재요청이 결제 시도를 추가하지 않는다").isEqualTo(1);
            assertThat(virtualAccountCount(payment(order))).isEqualTo(1);
            assertThat(stock(product)).isEqualTo(3);
        }

        @Test
        @DisplayName("VA8 — 가상계좌 승인 타임아웃으로 우리 주문 PAYMENT_UNKNOWN 6분 경과, 토스 조회 WAITING_FOR_DEPOSIT 20,000원 + 계좌인데 결제수단 없음(null) → 우리 Payment 결제수단 VIRTUAL_ACCOUNT 유지, 우리 주문·Payment WAITING_FOR_DEPOSIT, 계좌 행 1개, 재고 3, 확정 1건")
        void nullLookupMethodKeepsStoredMethod() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            fakePaymentClient.willLookup(new PgPaymentLookup(
                    PgPaymentStatus.WAITING_FOR_DEPOSIT, SERVER_AMOUNT, null, LOOKUP_ACCOUNT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            Payment payment = payment(order);
            assertThat(payment.getMethod()).as("토스 응답에 결제수단이 없으면 저장한 값을 유지한다").isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(virtualAccountCount(payment)).isEqualTo(1);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("VA5 — VA1 뒤 같은 대사를 한 번 더 돌림 → WAITING_FOR_DEPOSIT은 승인 대사 대상이 아니라 PG 조회 0번, 계좌 행 1개 그대로")
        void secondRoundDoesNotTouchWaitingForDeposit() {
            // given
            Product product = saveProduct();
            Order order = paymentUnknownOrder(product, PaymentMethod.VIRTUAL_ACCOUNT);
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));
            reconciliationFacade.reconcilePayments();
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcilePayments();

            // then
            assertThat(result.targets()).isZero();
            assertThat(fakePaymentClient.lookupCallCount()).isZero();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(virtualAccountCount(payment(order))).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("취소 대사")
    class ReconcileCancels {

        @Test
        @DisplayName("C1 — 취소 타임아웃으로 CANCEL_UNKNOWN 6분 경과, PG 조회 CANCELED → 주문 CANCELED, 결제 CANCELED, 취소 시도 COMPLETED, 재고 5로 복구")
        void cancelUnknownCanceledBecomesCanceled() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 조회만 한다").isZero();
        }

        @Test
        @DisplayName("C2 — CANCEL_UNKNOWN 6분 경과, PG 조회 DONE(취소되지 않음) → 주문 PAID로 돌아감, 결제 APPROVED, 취소 시도 FAILED, 재고 3")
        void cancelUnknownNotCanceledRevertsToPaid() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
            assertThat(stock(product)).isEqualTo(3);
        }

        @Test
        @DisplayName("C10 — CANCEL_UNKNOWN 6분 경과, PG 조회 DONE으로 대사가 '취소 안 됨' 확정 → 취소 시도 FAILED + PAYMENT_CANCEL_NOT_APPLIED, 같은 키로 다시 취소하면 409 PAYMENT_CANCEL_NOT_APPLIED(PG 취소 0번), 새 키로 취소하면 새 시도로 CANCELED")
        void cancelNotAppliedReplayAndNewKey() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);
            reconciliationFacade.reconcileCancels();
            fakePaymentClient.reset();

            // when
            Throwable sameKey = catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            int cancelCallsAfterSameKey = fakePaymentClient.cancelCallCount();
            cancelFacade.cancel(order.getId(), "cancel-key-new", "단순 변심");

            // then
            assertThat(jdbcTemplate.queryForObject("SELECT failure_code FROM payment_cancel WHERE idempotency_key = ?",
                    String.class, "cancel-key-" + order.getId())).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(sameKey).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED));
            assertThat(cancelCallsAfterSameKey).as("같은 키 재요청은 PG를 부르지 않는다").isZero();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(stock(product)).isEqualTo(STOCK);
        }

        @Test
        @DisplayName("C3 — 서버 중단 추정: CANCELING 6분 경과, PG 조회 CANCELED → 주문 CANCELED, 결제 CANCELED, 취소 시도 COMPLETED, 재고 5")
        void agedCancelingCanceledBecomesCanceled() {
            // given
            Product product = saveProduct();
            Order order = paidOrder(product);
            cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 조회로 확정하고 취소를 다시 보내지 않는다").isZero();
            assertThat(itemCancelStatuses(order)).as("우리 주문 CANCELED면 전 항목 CANCELED").isNotEmpty().containsOnly("CANCELED");
        }

        @Test
        @DisplayName("C11 —서버 중단 추정: CANCELING 6분 경과(취소 시도 REQUESTED), PG 조회 DONE(취소되지 않음) → 주문 PAID로 돌아감, 결제 APPROVED, 취소 시도 FAILED + PAYMENT_CANCEL_NOT_APPLIED, 재고 3, PG 취소 0번")
        void agedCancelingNotCanceledRevertsToPaid() {
            // given
            Product product = saveProduct();
            Order order = paidOrder(product);
            cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
            assertThat(jdbcTemplate.queryForObject("SELECT failure_code FROM payment_cancel WHERE order_id = ?",
                    String.class, order.getId())).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 취소를 다시 보내지 않는다").isZero();
        }

        @Test
        @DisplayName("C4 — CANCEL_UNKNOWN 6분 경과, PG 조회 NOT_FOUND_PAYMENT → 시스템 장애이므로 주문 CANCEL_REVIEW(사람 확인)로 빼고, 결제 APPROVED, 취소 시도 UNKNOWN, 재고 3 그대로, 다음 회차 대상에서 빠짐")
        void cancelUnknownNotFoundMovesToReview() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willLookupNotFound();

            // when
            Throwable thrown = catchThrowable(() -> reconciliationFacade.reconcileCancels());
            age(order, AGED_MINUTES); // 시간이 지나도 상태 때문에 빠지는지 보려고, CANCEL_REVIEW 전이로 갱신된 updated_at을 다시 옮긴다
            ReconciliationRoundResult next = reconciliationFacade.reconcileCancels();

            // then
            assertThat(thrown).as("건 하나의 장애로 회차가 예외로 끝나지 않는다").isNull();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_REVIEW);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(next.targets()).as("CANCEL_REVIEW는 대사 대상이 아니다").isZero();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("C7 — 서버 중단 추정: CANCELING 6분 경과(취소 시도 REQUESTED), PG 조회 NOT_FOUND_PAYMENT → 주문 CANCEL_REVIEW, 취소 시도 UNKNOWN, 결제 APPROVED, 재고 3")
        void agedCancelingNotFoundMovesToReview() {
            // given
            Product product = saveProduct();
            Order order = paidOrder(product);
            cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookupNotFound();

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_REVIEW);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(stock(product)).isEqualTo(3);
        }

        @Test
        @DisplayName("C8 — CANCEL_REVIEW 주문을 사람이 되돌림(수동) → CANCEL_UNKNOWN, 5분 경과 후 PG 조회 CANCELED → 주문 CANCELED, 결제 CANCELED, 취소 시도 COMPLETED, 재고 5")
        void reopenedReviewIsReconciledAgain() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willLookupNotFound();
            reconciliationFacade.reconcileCancels();

            // when
            reconciliationStateService.reopenCancelReview(order.getId());
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
            age(order, AGED_MINUTES);
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(itemCancelStatuses(order)).as("우리 주문 CANCELED면 전 항목 CANCELED").isNotEmpty().containsOnly("CANCELED");
        }

        @Test
        @DisplayName("C9 — CANCEL_REVIEW 주문에 새 키로 취소 요청 → 409 PAYMENT_IN_PROGRESS, 취소 시도 기록 추가 없음, PG 취소 0번")
        void cancelRequestOnReviewIsInProgress() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willLookupNotFound();
            reconciliationFacade.reconcileCancels();
            fakePaymentClient.reset();

            // when
            Throwable thrown = catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-new", "단순 변심"));

            // then
            assertThat(thrown).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS));
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_cancel WHERE order_id = ?",
                    Integer.class, order.getId())).isEqualTo(1);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
            assertThat(orderStatus(order)).as("거절이 사람 확인 상태를 바꾸지 않는다").isEqualTo(OrderStatus.CANCEL_REVIEW);
        }

        @Test
        @DisplayName("C6 — CANCEL_UNKNOWN 6분 경과, PG 조회 거절(일반 404 NOT_FOUND) → 회차는 예외 없이 끝나고 아무것도 바꾸지 않음, 건너뜀 1건, PG 실패 0건")
        void cancelLookupRejectedIsSkipped() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willRejectLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.pgFailures()).isZero();
        }

        @Test
        @DisplayName("C5 — CANCEL_UNKNOWN 6분 경과, PG 조회 타임아웃 → 아무것도 바꾸지 않음 (주문 CANCEL_UNKNOWN, 결제 APPROVED, 취소 시도 UNKNOWN, 재고 3), PG 실패 1건, 다음 회차에 다시 조회")
        void cancelLookupTimeoutChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownOrder(product);
            fakePaymentClient.willTimeoutLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 취소를 다시 보내지 않는다").isZero();
            assertThat(result.pgFailures()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("취소 대사 — 입금 전 취소 (phase-05 5-4 7단계)")
    class ReconcileCancelsBeforeDeposit {

        @Test
        @DisplayName("DC1 — 상품 1 × 재고 5, 수량 2, 입금 전 취소 타임아웃으로 CANCEL_UNKNOWN 6분 경과(결제 WAITING_FOR_DEPOSIT), PG 조회 CANCELED → 주문 CANCELED, 결제 CANCELED, 취소 시도 COMPLETED, 재고 5로 복구, PG 취소 0번")
        void cancelUnknownBeforeDepositCanceledBecomesCanceled() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownBeforeDepositOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 조회만 한다").isZero();
            assertThat(itemCancelStatuses(order)).as("우리 주문 CANCELED면 전 항목 CANCELED").isNotEmpty().containsOnly("CANCELED");
        }

        @Test
        @DisplayName("DC2 — 입금 전 취소 CANCEL_UNKNOWN 6분 경과, PG 조회 WAITING_FOR_DEPOSIT(취소되지 않음) → 주문 WAITING_FOR_DEPOSIT으로 돌아감(PAID 아님), 결제 WAITING_FOR_DEPOSIT, 취소 시도 FAILED + PAYMENT_CANCEL_NOT_APPLIED, 재고 3, 토스 취소 0번. 이어서 같은 키로 다시 취소하면 409 PAYMENT_CANCEL_NOT_APPLIED(토스 취소 0번), 새 키로 취소하면 새 시도로 우리 주문·Payment CANCELED, 재고 5")
        void cancelUnknownBeforeDepositNotCanceledReturnsToWaiting() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownBeforeDepositOrder(product);
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(result.applied()).isEqualTo(1);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
            assertThat(cancelFailureCode(order)).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 취소를 다시 보내지 않는다").isZero();

            // when: 같은 키 재전송, 이어서 새 키로 다시 취소
            Throwable sameKey = catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            int cancelCallsAfterSameKey = fakePaymentClient.cancelCallCount();
            PaymentResponse retried = cancelFacade.cancel(order.getId(), "cancel-key-new", "단순 변심");

            // then
            assertThat(sameKey).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED));
            assertThat(cancelCallsAfterSameKey).as("같은 키 재요청은 토스를 부르지 않는다").isZero();
            assertThat(fakePaymentClient.cancelCallCount()).as("새 키는 새 시도로 토스 취소 1번").isEqualTo(1);
            assertThat(retried.orderStatus()).isEqualTo(OrderStatus.CANCELED);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(stock(product)).isEqualTo(STOCK);
        }

        @Test
        @DisplayName("DC3 — 서버 중단 추정: 입금 전 취소 CANCELING 6분 경과(취소 시도 REQUESTED, 결제 WAITING_FOR_DEPOSIT), PG 조회 WAITING_FOR_DEPOSIT → 주문 WAITING_FOR_DEPOSIT, 취소 시도 FAILED + PAYMENT_CANCEL_NOT_APPLIED, 재고 3, PG 취소 0번")
        void agedCancelingBeforeDepositNotCanceledReturnsToWaiting() {
            // given
            Product product = saveProduct();
            Order order = waitingForDepositOrder(product);
            cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(issuedLookup(PaymentMethod.VIRTUAL_ACCOUNT));

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelFailureCode(order)).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
        }

        @Test
        @DisplayName("DC4 — 입금 전 취소 CANCEL_UNKNOWN인 사이 고객이 입금해 웹훅 확인 요청이 찍힘, PG 조회 DONE 20,000원 → 취소 대사는 PAID가 아니라 WAITING_FOR_DEPOSIT으로 돌려놓고(확정은 입금 대사 몫), 확인 요청은 남아 있어 이어진 입금 대사가 조회해 deposit_seen_at을 찍는다")
        void depositDuringCancelIsHandedToDepositReconciliation() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownBeforeDepositOrder(product);
            jdbcTemplate.update("UPDATE payment_virtual_account SET check_requested_at = NOW(6) WHERE payment_id = ?",
                    payment(order).getId());
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            reconciliationFacade.reconcileCancels();
            OrderStatus afterCancelRound = orderStatus(order);
            boolean markKept = virtualAccount(payment(order)).getCheckRequestedAt() != null;
            reconciliationFacade.reconcileDeposits();

            // then
            assertThat(afterCancelRound).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(markKept).as("취소 대사는 계좌 행의 확인 요청을 건드리지 않는다").isTrue();
            assertThat(cancelFailureCode(order)).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(virtualAccount(payment(order)).getDepositSeenAt()).as("입금 대사가 DONE을 처음 봄").isNotNull();
            assertThat(orderStatus(order)).as("확정 대기 5분 전이라 아직 PAID 아님").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
            assertThat(payment(order).getStatus()).as("입금 확정 대기 중이라 우리 Payment는 아직 WAITING_FOR_DEPOSIT").isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
        }

        @Test
        @DisplayName("DC5 — 서버 중단 추정: 입금 전 취소 CANCELING 6분 경과(취소 시도 REQUESTED, 우리 Payment WAITING_FOR_DEPOSIT), 토스 조회 CANCELED → 우리 주문 CANCELED, 우리 Payment CANCELED, 취소 시도 COMPLETED, 전 항목 CANCELED, 재고 5로 복구, 토스 취소 0번")
        void agedCancelingBeforeDepositCanceledBecomesCanceled() {
            // given
            Product product = saveProduct();
            Order order = waitingForDepositOrder(product);
            cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(result.applied()).isEqualTo(1);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(itemCancelStatuses(order)).isNotEmpty().containsOnly("CANCELED");
            assertThat(stock(product)).as("입금 전 취소 확정은 쥐고 있던 재고를 돌려준다").isEqualTo(STOCK);
            assertThat(fakePaymentClient.cancelCallCount()).as("대사는 조회만 한다").isZero();
        }

        @Test
        @DisplayName("DC6 — 서버 중단 추정: 입금 전 취소 CANCELING 6분 경과(취소 시도 REQUESTED, 우리 Payment WAITING_FOR_DEPOSIT), 토스 조회 DONE 20,000원(취소 중 고객이 입금) → 우리 주문 PAID가 아니라 WAITING_FOR_DEPOSIT, 우리 Payment WAITING_FOR_DEPOSIT, 취소 시도 FAILED + PAYMENT_CANCEL_NOT_APPLIED, 재고 3, 토스 취소 0번")
        void agedCancelingBeforeDepositWithDepositReturnsToWaiting() {
            // given
            Product product = saveProduct();
            Order order = waitingForDepositOrder(product);
            cancelStateService.startCanceling(new StartCancelCommand(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
            age(order, AGED_MINUTES);
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(result.applied()).isEqualTo(1);
            assertThat(orderStatus(order)).as("우리 주문 PAID 확정은 입금 대사가 확정 대기를 거쳐 한다 (decisions '취소 대사에서 토스 결제 WAITING_FOR_DEPOSIT')")
                    .isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
            assertThat(cancelFailureCode(order)).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(itemCancelStatuses(order)).isNotEmpty().containsOnly("NOT_CANCELED");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("DC7 — 입금 전 취소 CANCEL_UNKNOWN 6분 경과, 토스 조회 NOT_FOUND_PAYMENT → 우리 주문 CANCEL_REVIEW, 우리 Payment WAITING_FOR_DEPOSIT, 취소 시도 UNKNOWN, 재고 3 그대로. 사람이 다시 열면(CANCEL_UNKNOWN) 6분 뒤 토스 조회 CANCELED로 우리 주문·Payment CANCELED, 재고 5")
        void cancelUnknownBeforeDepositNotFoundMovesToReviewAndReopens() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownBeforeDepositOrder(product);
            fakePaymentClient.willLookupNotFound();

            // when
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_REVIEW);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();

            // when: 사람이 원인을 고친 뒤 다시 연다
            reconciliationStateService.reopenCancelReview(order.getId());
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
            age(order, AGED_MINUTES);
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);
            reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(itemCancelStatuses(order)).isNotEmpty().containsOnly("CANCELED");
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(2);
        }

        @Test
        @DisplayName("DC8 — 입금 전 취소 CANCEL_UNKNOWN 6분 경과, 토스 조회 타임아웃 → 아무것도 바꾸지 않음(우리 주문 CANCEL_UNKNOWN, 우리 Payment WAITING_FOR_DEPOSIT, 취소 시도 UNKNOWN, 재고 3), PG 실패 1건, 건너뜀 0건, 토스 취소 0번")
        void cancelBeforeDepositLookupTimeoutChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownBeforeDepositOrder(product);
            fakePaymentClient.willTimeoutLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(result.pgFailures()).isEqualTo(1);
            assertThat(result.skipped()).isZero();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }

        @Test
        @DisplayName("DC9 — 입금 전 취소 CANCEL_UNKNOWN 6분 경과, 토스 조회 거절(일반 404 NOT_FOUND) → 회차는 예외 없이 끝나고 아무것도 바꾸지 않음(우리 주문 CANCEL_UNKNOWN, 우리 Payment WAITING_FOR_DEPOSIT, 취소 시도 UNKNOWN, 재고 3), 건너뜀 1건, PG 실패 0건")
        void cancelBeforeDepositLookupRejectedIsSkipped() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownBeforeDepositOrder(product);
            fakePaymentClient.willRejectLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("UNKNOWN");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.pgFailures()).isZero();
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }
    }

    @Nested
    @DisplayName("취소 대사 — 입금 후 가상계좌 취소 (phase-05 5-4)")
    class ReconcileCancelsAfterDeposit {

        @Test
        @DisplayName("C12 — 입금 후(우리 주문 PAID, 우리 Payment APPROVED, 결제수단 VIRTUAL_ACCOUNT) 환불 계좌와 함께 취소하다 토스 타임아웃으로 우리 주문 CANCEL_UNKNOWN 6분 경과, 토스 조회 CANCELED → 환불 계좌 없이 조회만으로 우리 주문 CANCELED, 우리 Payment CANCELED, 취소 시도 COMPLETED, 전 항목 CANCELED, 재고 5로 복구, 토스 취소 0번")
        void cancelUnknownAfterDepositCanceledBecomesCanceled() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownAfterDepositOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(result.applied()).isEqualTo(1);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELED);
            assertThat(payment.getMethod()).isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
            assertThat(cancelAttemptStatus(order)).isEqualTo("COMPLETED");
            assertThat(itemCancelStatuses(order)).isNotEmpty().containsOnly("CANCELED");
            assertThat(stock(product)).isEqualTo(STOCK);
            assertThat(fakePaymentClient.cancelCallCount()).as("취소 대사는 조회만 하므로 환불 계좌가 필요 없다").isZero();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("C13 — 입금 후(우리 주문 PAID, 우리 Payment APPROVED, 결제수단 VIRTUAL_ACCOUNT) 환불 계좌와 함께 취소하다 토스 타임아웃으로 우리 주문 CANCEL_UNKNOWN 6분 경과, 토스 조회 DONE 20,000원(취소되지 않음) → 우리 주문 PAID로 돌아감(우리 Payment APPROVED이므로 WAITING_FOR_DEPOSIT 아님), 취소 시도 FAILED + PAYMENT_CANCEL_NOT_APPLIED, 전 항목 NOT_CANCELED, 재고 3 그대로, 토스 취소 0번")
        void cancelUnknownAfterDepositNotCanceledRevertsToPaid() {
            // given
            Product product = saveProduct();
            Order order = cancelUnknownAfterDepositOrder(product);
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileCancels();

            // then
            assertThat(result.applied()).isEqualTo(1);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(cancelAttemptStatus(order)).isEqualTo("FAILED");
            assertThat(cancelFailureCode(order)).isEqualTo(ErrorCode.PAYMENT_CANCEL_NOT_APPLIED.name());
            assertThat(itemCancelStatuses(order)).isNotEmpty().containsOnly("NOT_CANCELED");
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.cancelCallCount()).isZero();
        }
    }

    // ---- 대상 상태 만들기 (실제 흐름으로 만든 뒤 시간만 옮긴다) ----

    /** 승인 타임아웃 → PAYMENT_UNKNOWN / UNKNOWN, 재고 3 */
    private Order paymentUnknownOrder(Product product) {
        return paymentUnknownOrder(product, PaymentMethod.CARD);
    }

    private Order paymentUnknownOrder(Product product, PaymentMethod method) {
        Order order = saveOrder(product);
        fakePaymentClient.willTimeout();
        catchThrowable(() -> approve(order, method));
        age(order, AGED_MINUTES);
        fakePaymentClient.reset();
        return order;
    }

    /** 결제 시작만 커밋되고 PG 호출 결과가 기록되지 않음(서버 중단) → PAYING / REQUESTED, 재고 차감 */
    private Order payingOrder(Product product) {
        return payingOrder(product, PaymentMethod.CARD);
    }

    private Order payingOrder(Product product, PaymentMethod method) {
        Order order = saveOrder(product);
        approveStateService.startPaying(new StartPayingCommand(
                order.getId(), "key-" + order.getId(), order.getTotalPrice(), "payment-key-" + order.getId(), method));
        return order;
    }

    /** 다른 금액으로 승인 → 보상 취소 타임아웃 → PAYMENT_UNKNOWN / UNKNOWN + PAYMENT_CANCEL_FAILED, 재고 3 */
    private Order compensationFailedOrder(Product product, long approvedAmount) {
        Order order = saveOrder(product);
        fakePaymentClient.willApproveWithAmount(approvedAmount);
        fakePaymentClient.willTimeoutCancel();
        catchThrowable(() -> approve(order));
        assertThat(payment(order).getFailureCode()).as("준비 확인").isEqualTo(ErrorCode.PAYMENT_CANCEL_FAILED.name());
        age(order, AGED_MINUTES);
        fakePaymentClient.reset();
        return order;
    }

    private Order paidOrder(Product product) {
        Order order = saveOrder(product);
        approve(order);
        return order;
    }

    /** 가상계좌 발급 → WAITING_FOR_DEPOSIT / WAITING_FOR_DEPOSIT + 계좌 행, 재고 3 */
    private Order waitingForDepositOrder(Product product) {
        Order order = saveOrder(product);
        fakePaymentClient.willIssueVirtualAccount();
        approve(order, PaymentMethod.VIRTUAL_ACCOUNT);
        fakePaymentClient.reset();
        return order;
    }

    /** 가상계좌 발급 → 입금 전 취소 타임아웃 → CANCEL_UNKNOWN / 결제 WAITING_FOR_DEPOSIT / 취소 시도 UNKNOWN, 재고 3 */
    private Order cancelUnknownBeforeDepositOrder(Product product) {
        Order order = waitingForDepositOrder(product);
        fakePaymentClient.willTimeoutCancel();
        catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
        age(order, AGED_MINUTES);
        fakePaymentClient.reset();
        return order;
    }

    private static final RefundReceiveAccount REFUND_ACCOUNT = new RefundReceiveAccount("088", "12345678901234", "홍길동");

    /**
     * 가상계좌 발급 → 입금 확정(우리 주문 PAID, 우리 Payment APPROVED) → 환불 계좌와 함께 취소 타임아웃
     * → CANCEL_UNKNOWN / 우리 Payment APPROVED / 취소 시도 UNKNOWN, 재고 3.
     * 입금 확정은 입금 대사의 확정 대기를 기다리지 않고 도메인 메서드로 바로 만든다. ({@code PaymentCancelTest.depositedVirtualAccount}와 같다)
     */
    private Order cancelUnknownAfterDepositOrder(Product product) {
        Order order = waitingForDepositOrder(product);
        transactionTemplate.executeWithoutResult(status -> {
            Order found = orderRepository.findByIdForUpdate(order.getId()).orElseThrow();
            found.confirmDeposit();
            paymentRepository.findByOrderId(order.getId()).orElseThrow().confirmDeposit(order.getTotalPrice());
        });
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.PAID);
        assertThat(payment(order).getStatus()).as("준비 확인").isEqualTo(PaymentStatus.APPROVED);
        fakePaymentClient.willTimeoutCancel();
        catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심", REFUND_ACCOUNT));
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThat(fakePaymentClient.cancelRefundAccounts()).as("준비 확인: 입금 후 취소는 환불 계좌를 토스에 보낸다")
                .isNotEmpty().containsOnly(Optional.of(REFUND_ACCOUNT));
        age(order, AGED_MINUTES);
        fakePaymentClient.reset();
        return order;
    }

    /** 주문 항목마다의 cancel_status */
    private List<String> itemCancelStatuses(Order order) {
        return jdbcTemplate.queryForList(
                "SELECT cancel_status FROM order_item WHERE order_id = ?", String.class, order.getId());
    }

    private String cancelFailureCode(Order order) {
        return jdbcTemplate.queryForObject(
                "SELECT failure_code FROM payment_cancel WHERE order_id = ?", String.class, order.getId());
    }

    /** 승인 → 취소 타임아웃 → CANCEL_UNKNOWN / 결제 APPROVED / 취소 시도 UNKNOWN, 재고 3 */
    private Order cancelUnknownOrder(Product product) {
        Order order = paidOrder(product);
        fakePaymentClient.willTimeoutCancel();
        catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
        age(order, AGED_MINUTES);
        fakePaymentClient.reset();
        return order;
    }

    private void approve(Order order) {
        approve(order, PaymentMethod.CARD);
    }

    private void approve(Order order, PaymentMethod method) {
        approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), method);
    }

    /** 조회 응답의 가상계좌. 결제 조회에는 secret이 없다. */
    private static final PgVirtualAccount LOOKUP_ACCOUNT =
            new PgVirtualAccount("88", "X1234567890", LocalDateTime.of(2026, 12, 11, 23, 59, 59), null);

    private PgPaymentLookup issuedLookup(PaymentMethod method) {
        return new PgPaymentLookup(PgPaymentStatus.WAITING_FOR_DEPOSIT, SERVER_AMOUNT, method, LOOKUP_ACCOUNT);
    }

    private PaymentVirtualAccount virtualAccount(Payment payment) {
        return virtualAccountRepository.findByPaymentId(payment.getId()).orElseThrow();
    }

    private int virtualAccountCount(Payment payment) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_virtual_account WHERE payment_id = ?", Integer.class, payment.getId());
    }

    /**
     * 조회를 부른 순서대로 결과를 정하는 클라이언트. {@code true}면 DONE(서버 금액), {@code false}면 타임아웃.
     * 어느 주문이 몇 번째로 조회되는지와 상관없이 "실패·성공이 섞인 회차"를 만든다.
     */
    private PaymentClient lookupInOrder(AtomicInteger calls, boolean... succeeds) {
        return new PaymentClient() {
            @Override
            public PgApproveResult approve(PgApproveRequest request) {
                return fakePaymentClient.approve(request);
            }

            @Override
            public PgCancelResult cancel(String paymentKey, String reason, String idempotencyKey,
                                         RefundReceiveAccount refundReceiveAccount) {
                return fakePaymentClient.cancel(paymentKey, reason, idempotencyKey, refundReceiveAccount);
            }

            @Override
            public Optional<PgPaymentLookup> lookup(String paymentKey) {
                int index = calls.getAndIncrement();
                if (index < succeeds.length && succeeds[index]) {
                    return Optional.of(new PgPaymentLookup(PgPaymentStatus.DONE, SERVER_AMOUNT));
                }
                throw new PaymentTimeoutException();
            }
        };
    }

    /** 시각은 JVM 기준으로 넣는다. (엔티티의 @UpdateTimestamp와 같은 시계) */
    private void age(Order order, int minutes) {
        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusMinutes(minutes), order.getId());
    }

    private Product saveProduct() {
        return saveProduct(STOCK);
    }

    private Product saveProduct(int stock) {
        return productRepository.save(Product.create("키보드", PRICE, stock));
    }

    private Order saveOrder(Product product) {
        return orderRepository.save(Order.create(100L, List.of(new OrderLine(product, QUANTITY))));
    }

    private int stock(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStock();
    }

    private OrderStatus orderStatus(Order order) {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }

    private Payment payment(Order order) {
        return paymentRepository.findByOrderId(order.getId()).orElseThrow();
    }

    private String cancelAttemptStatus(Order order) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM payment_cancel WHERE order_id = ?", String.class, order.getId());
    }
}
