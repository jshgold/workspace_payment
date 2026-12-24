package com.payment.payment.facade;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentClient;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.PgApproveRequest;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.domain.PgCancelResult;
import com.payment.payment.domain.RefundReceiveAccount;
import com.payment.payment.domain.PgPaymentLookup;
import com.payment.payment.domain.PgPaymentStatus;
import com.payment.payment.domain.PgVirtualAccount;
import com.payment.payment.dto.ReconciliationRoundResult;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.payment.service.PaymentReconciliationStateService;
import com.payment.payment.service.PessimisticLockPaymentStateService;
import com.payment.payment.service.ReconciliationProperties;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * phase-05 5-4 6단계 입금 대사(세 번째 회차) 테스트. (virtual-account.md "입금 대사")
 * <p>
 * 조건: 상품 가격 10,000원, 재고 5, 주문 수량 2 (서버 금액 20,000원, 가상계좌 발급 후 재고 3). 가짜 PG.
 * 입금 대기 주문은 실제 승인 흐름(가짜 PG 계좌 발급)으로 만들고, 시간 경과는 계좌 행의 시각 컬럼을 옮겨 만든다.
 * 설정값: 입금 확정 대기 5분, 만료 여유 10분 (application.yaml 기본값).
 */
class DepositReconciliationTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;
    private static final int STOCK = 5;
    private static final int QUANTITY = 2;
    private static final long SERVER_AMOUNT = PRICE * QUANTITY;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentVirtualAccountRepository virtualAccountRepository;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService approveStateService;

    @Autowired
    private PaymentReconciliationStateService reconciliationStateService;

    @Autowired
    private PaymentReconciliationFacade reconciliationFacade;

    @Autowired
    private ReconciliationProperties reconciliationProperties;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private PaymentFacade approveFacade;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
        approveFacade = new PaymentFacade(approveStateService, fakePaymentClient);
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.execute("DELETE FROM payment_virtual_account");
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @Nested
    @DisplayName("입금 확인과 확정 대기")
    class ConfirmDeposit {

        @Test
        @DisplayName("D1 — 상품 1 × 재고 5, 수량 2, 입금 대기 주문에 웹훅 확인 요청, PG 조회 DONE 20,000원(처음 봄) → deposit_seen_at 찍힘, 확인 요청 지워짐, 주문·결제 WAITING_FOR_DEPOSIT 유지, 재고 3, PG 조회 1번")
        void firstDoneStartsConfirmWait() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            PaymentVirtualAccount account = account(order);
            assertThat(account.getDepositSeenAt()).as("확정 대기 시작").isNotNull();
            assertThat(account.getCheckRequestedAt()).isNull();
            assertThat(orderStatus(order)).as("처음 본 DONE으로는 PAID가 되지 않는다").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(payment(order).getApprovedAmount()).as("승인 금액은 입금 확정 때 채운다").isNull();
            assertThat(payment(order).getFailureCode()).isNull();
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.errors()).isZero();
            assertThat(result.pgFailures()).isZero();
        }

        @Test
        @DisplayName("D2 — 입금 대기 주문, deposit_seen_at 6분 전(확정 대기 5분 지남), 확인 요청 없음, PG 조회 DONE 20,000원 → 주문 PAID, 결제 APPROVED + 승인 금액 20,000, 재고 3 그대로, 확정 1건")
        void doneAfterConfirmWaitBecomesPaid() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            seeDeposit(order, minutesAgo(6));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(payment.getApprovedAmount()).as("가상계좌의 승인 금액은 입금 확정 때 채운다").isEqualTo(SERVER_AMOUNT);
            assertThat(stock(product)).as("→ PAID는 재고를 건드리지 않는다").isEqualTo(3);
            assertThat(result.applied()).isEqualTo(1);
        }

        @Test
        @DisplayName("D3 — 입금 대기 주문, deposit_seen_at 2분 전(확정 대기 중), 확인 요청 없음 → 대상이 아니라 PG 조회 0번, 주문 WAITING_FOR_DEPOSIT")
        void waitingInConfirmWaitIsNotTarget() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            seeDeposit(order, minutesAgo(2));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(fakePaymentClient.lookupCallCount()).isZero();
            assertThat(result.targets()).isZero();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        }

        @Test
        @DisplayName("D4 — 입금 대기 주문, deposit_seen_at 2분 전 + 웹훅 확인 요청(재전송), PG 조회 DONE → 확정 대기 중이라 WAITING_FOR_DEPOSIT 유지, deposit_seen_at 처음 시각 그대로, 확인 요청 지워짐")
        void doneDuringConfirmWaitKeepsFirstSeenAt() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            LocalDateTime firstSeen = minutesAgo(2);
            seeDeposit(order, firstSeen);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            PaymentVirtualAccount account = account(order);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(account.getDepositSeenAt()).as("확정 대기는 처음 본 시각부터 센다").isEqualTo(firstSeen);
            assertThat(account.getCheckRequestedAt()).isNull();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment.getApprovedAmount()).isNull();
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("D5 — 은행 입금 취소: 입금 대기 주문, deposit_seen_at 2분 전 + 웹훅 확인 요청, PG 조회 WAITING_FOR_DEPOSIT → deposit_seen_at 지워짐(확정 대기 처음부터), 주문 WAITING_FOR_DEPOSIT, 재고 3, 확인 요청 지워짐")
        void bankReversalClearsDepositSeen() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            seeDeposit(order, minutesAgo(2));
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            PaymentVirtualAccount account = account(order);
            assertThat(account.getDepositSeenAt()).isNull();
            assertThat(account.getCheckRequestedAt()).isNull();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment.getApprovedAmount()).isNull();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("D6 — 입금 대기 주문, deposit_seen_at 6분 전, PG 조회 DONE 15,000원(서버 20,000원과 다름) → 바꾸지 않음(WAITING_FOR_DEPOSIT, 결제 WAITING_FOR_DEPOSIT, 재고 3), 확정 0건")
        void amountMismatchChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            LocalDateTime seenAt = minutesAgo(6);
            seeDeposit(order, seenAt);
            fakePaymentClient.willLookup(new PgPaymentLookup(PgPaymentStatus.DONE, 15_000L, PaymentMethod.VIRTUAL_ACCOUNT, null));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(result.applied()).isZero();
            assertThat(payment(order).getApprovedAmount()).as("금액이 다르면 승인 금액을 채우지 않는다").isNull();
            assertThat(account(order).getDepositSeenAt()).as("바꾸지 않는다").isEqualTo(seenAt);
            assertThat(fakePaymentClient.lookupCallCount()).as("대상에서 빠진 것이 아니라 조회한 뒤 바꾸지 않았다").isEqualTo(1);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("D7 — 입금 대기 주문(기한 23시간 남음) + 웹훅 확인 요청, 토스 조회 NOT_FOUND_PAYMENT → 바꾸지 않음(우리 주문·우리 Payment WAITING_FOR_DEPOSIT, 재고 3, deposit_seen_at 없음), 조회 응답을 받았으니 확인 요청 지워짐, 확정 0건·건너뜀 1건, 토스 조회 1번")
        void notFoundPaymentChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookupNotFound();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment.getFailureCode()).isNull();
            assertThat(stock(product)).isEqualTo(3);
            PaymentVirtualAccount account = account(order);
            assertThat(account.getDepositSeenAt()).isNull();
            assertThat(account.getCheckRequestedAt()).as("조회 응답(NOT_FOUND_PAYMENT)을 받았으면 지운다").isNull();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.pgFailures()).isZero();
            assertThat(result.errors()).isZero();
        }
    }

    @Nested
    @DisplayName("입금 기한 만료")
    class ExpireDeposit {

        @Test
        @DisplayName("E1 — 입금 대기 주문, 입금 기한 11분 전(여유 10분 지남), deposit_seen_at 없음, PG 조회 WAITING_FOR_DEPOSIT → 주문 FAILED, 결제 FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 5로 복구, 확정 1건")
        void expiredWaitingBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            setDueDate(order, minutesAgo(11));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
            assertThat(stock(product)).isEqualTo(5);
            assertThat(result.applied()).isEqualTo(1);
        }

        @Test
        @DisplayName("E2 — 입금 대기 주문, 입금 기한 11분 전, PG 조회 CANCELED → 주문 FAILED, 결제 FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 5")
        void expiredCanceledBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            setDueDate(order, minutesAgo(11));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.CANCELED));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(payment(order).getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
            assertThat(stock(product)).isEqualTo(5);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getApprovedAmount()).isNull();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("E3 — 기한 전에 입금, 토스 반영이 늦음: 입금 대기 주문, 입금 기한 11분 전, PG 조회 DONE 20,000원 → 만료하지 않고 deposit_seen_at 찍음, 주문 WAITING_FOR_DEPOSIT, 재고 3")
        void lateReflectedDepositIsNotExpired() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            setDueDate(order, minutesAgo(11));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(account(order).getDepositSeenAt()).isNotNull();
            assertThat(stock(product)).isEqualTo(3);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment.getApprovedAmount()).isNull();
            assertThat(payment.getFailureCode()).as("만료로 닫지 않았다").isNull();
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("E4 — 입금 대기 주문, 입금 기한 5분 전(여유 10분 안 지남), 확인 요청 없음 → 대상이 아니라 PG 조회 0번, 주문 WAITING_FOR_DEPOSIT, 재고 3")
        void withinGraceIsNotTarget() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            setDueDate(order, minutesAgo(5));

            // when
            reconciliationFacade.reconcileDeposits();

            // then
            assertThat(fakePaymentClient.lookupCallCount()).isZero();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
        }

        @Test
        @DisplayName("E5 — 입금 대기 주문, 기한 전(23시간 남음) + 웹훅 확인 요청, PG 조회 CANCELED → 만료 판정 대상이 아니라 바꾸지 않음(WAITING_FOR_DEPOSIT, 재고 3), 확인 요청 지워짐")
        void canceledBeforeDueChangesNothing() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.CANCELED));

            // when
            reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(account(order).getCheckRequestedAt()).isNull();
        }

        /**
         * 기한 전에 입금을 봤다가(deposit_seen_at) 은행이 입금을 취소했고, 그 사이 기한 + 여유가 지났다.
         * 만료로 닫을 때는 deposit_seen_at을 지우지 않는다(decisions.md "입금 기한 만료 때 deposit_seen_at", 2026-12-16).
         * 읽는 곳이 모두 우리 주문 WAITING_FOR_DEPOSIT만 봐서 FAILED에 남아도 동작이 같고, 입금이 보였다가 사라진 흔적으로 남는다.
         */
        @Test
        @DisplayName("E6 — 입금 기한 11분 전(여유 10분 지남) + 이전 deposit_seen_at 2분 전 + 웹훅 확인 요청(1분 전), 토스 조회 WAITING_FOR_DEPOSIT(은행 입금 취소) → 우리 주문 FAILED, 우리 Payment FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 5로 복구, 확인 요청 지워짐, deposit_seen_at은 남음(만료 때는 지우지 않음), 확정 1건")
        void expiredWithStaleDepositSeenBecomesFailed() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            setDueDate(order, minutesAgo(11));
            LocalDateTime firstSeen = minutesAgo(2);
            seeDeposit(order, firstSeen);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
            assertThat(stock(product)).isEqualTo(5);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(result.errors()).isZero();
            PaymentVirtualAccount account = account(order);
            assertThat(account.getCheckRequestedAt()).isNull();
            assertThat(account.getDepositSeenAt())
                    .as("decisions.md: 입금 기한 만료 때 deposit_seen_at은 지우지 않는다").isEqualTo(firstSeen);
        }

        @Test
        @DisplayName("E7 — 상품 2개 주문(상품 A 재고 5 × 수량 2, 상품 B 재고 5 × 수량 1, 발급 후 재고 A 3·B 4), 입금 기한 11분 전, 토스 조회 WAITING_FOR_DEPOSIT → 우리 주문 FAILED, 우리 Payment FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 A 5·B 5로 상품마다 복구, 확정 1건")
        void expiredMultiItemOrderRestoresEveryProduct() {
            // given
            Product productA = saveProduct();
            Product productB = productRepository.save(Product.create("마우스", 5_000L, STOCK));
            Order order = twoProductWaitingOrder(productA, productB);
            assertThat(stock(productA)).as("준비 확인").isEqualTo(3);
            assertThat(stock(productB)).as("준비 확인").isEqualTo(4);
            setDueDate(order, minutesAgo(11));
            fakePaymentClient.willLookup(new PgPaymentLookup(PgPaymentStatus.WAITING_FOR_DEPOSIT, order.getTotalPrice(),
                    PaymentMethod.VIRTUAL_ACCOUNT, null));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            Payment payment = payment(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
            assertThat(stock(productA)).isEqualTo(5);
            assertThat(stock(productB)).isEqualTo(5);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }
    }

    @Nested
    @DisplayName("PAID·FAILED 주문의 확인 요청 (대상 범위 A)")
    class SettledOrders {

        @Test
        @DisplayName("S1 — 확정 대기를 넘긴 은행 입금 취소: PAID 주문 + 웹훅 확인 요청, PG 조회 WAITING_FOR_DEPOSIT → 주문 PAID·결제 APPROVED 그대로(역행 간선 없음), 재고 3, 확인 요청 지워짐, PG 조회 1번")
        void paidOrderWithReversalStaysPaid() {
            // given
            Product product = saveProduct();
            Order order = paidVirtualAccountOrder(product);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(account(order).getCheckRequestedAt()).isNull();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.applied()).isZero();
        }

        @Test
        @DisplayName("S2 — 만료 뒤 입금: 입금 기한 만료로 FAILED 주문 + 웹훅 확인 요청, PG 조회 DONE → 주문·결제 FAILED 그대로, 재고 5 그대로, 확인 요청 지워짐")
        void expiredOrderWithDepositStaysFailed() {
            // given
            Product product = saveProduct();
            Order order = expiredVirtualAccountOrder(product);
            requestCheck(order, minutesAgo(1));
            fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(stock(product)).isEqualTo(5);
            assertThat(account(order).getCheckRequestedAt()).isNull();
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            Payment payment = payment(order);
            assertThat(payment.getFailureCode()).as("만료 사유가 그대로다").isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
            assertThat(payment.getApprovedAmount()).as("뒤늦은 입금으로 승인 금액을 채우지 않는다").isNull();
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.errors()).isZero();
        }

        @Test
        @DisplayName("S3 — PAID 주문, 확인 요청 없음 → 대상이 아니라 PG 조회 0번 (정상 흐름에서 조회가 늘지 않음)")
        void paidOrderWithoutCheckIsNotTarget() {
            // given
            Product product = saveProduct();
            paidVirtualAccountOrder(product);

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(fakePaymentClient.lookupCallCount()).isZero();
            assertThat(result.targets()).isZero();
        }

        @Test
        @DisplayName("S4 — CANCELING 주문(계좌 행 있음) + 웹훅 확인 요청 → 대상 상태가 아니라 PG 조회 0번, 확인 요청 남음")
        void cancelingOrderIsNotTarget() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            requestCheck(order, minutesAgo(1));
            jdbcTemplate.update("UPDATE orders SET status = 'CANCELING' WHERE id = ?", order.getId());

            // when
            reconciliationFacade.reconcileDeposits();

            // then
            assertThat(fakePaymentClient.lookupCallCount()).isZero();
            assertThat(account(order).getCheckRequestedAt()).isNotNull();
        }

        @Test
        @DisplayName("S5 — 우리 주문 CANCELED(계좌 행 있음) + 웹훅 확인 요청(우리 취소에 따라온 웹훅) → 대상 상태가 아니라 대상 0건, 토스 조회 0번, 확인 요청 남음(지우지 않음), 우리 주문 CANCELED 그대로")
        void canceledOrderIsNotTarget() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            LocalDateTime requestedAt = minutesAgo(1);
            requestCheck(order, requestedAt);
            jdbcTemplate.update("UPDATE orders SET status = 'CANCELED' WHERE id = ?", order.getId());

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            assertThat(result.targets()).isZero();
            assertThat(fakePaymentClient.lookupCallCount()).isZero();
            assertThat(account(order).getCheckRequestedAt()).as("취소된 주문의 표시는 남는다").isEqualTo(requestedAt);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        }
    }

    @Nested
    @DisplayName("조회 실패와 확인 요청 보존")
    class LookupFailures {

        @Test
        @DisplayName("F1 — 입금 대기 주문 + 웹훅 확인 요청, PG 조회 타임아웃 → 아무것도 바꾸지 않음, 확인 요청 남음(다음 회차에 다시 봄), PG 실패 1건")
        void lookupTimeoutKeepsCheckRequest() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            LocalDateTime requestedAt = minutesAgo(1);
            requestCheck(order, requestedAt);
            fakePaymentClient.willTimeoutLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            PaymentVirtualAccount account = account(order);
            assertThat(account.getCheckRequestedAt()).isEqualTo(requestedAt);
            assertThat(account.getDepositSeenAt()).isNull();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(result.pgFailures()).isEqualTo(1);
        }

        @Test
        @DisplayName("F2 — 조회하는 사이 새 웹훅: 입금 대기 주문 + 확인 요청(1분 전), 조회 도중 웹훅이 새 시각을 찍고 조회는 DONE → deposit_seen_at 찍힘, 확인 요청은 새 시각으로 남음(읽은 값과 달라 지우지 않음)")
        void newWebhookDuringLookupIsNotLost() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            requestCheck(order, minutesAgo(1));
            Long accountId = account(order).getId();
            LocalDateTime newRequest = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
            PaymentReconciliationFacade facade = new PaymentReconciliationFacade(reconciliationStateService,
                    lookupWhileWebhookArrives(accountId, newRequest), reconciliationProperties);

            // when
            facade.reconcileDeposits();

            // then
            PaymentVirtualAccount account = account(order);
            assertThat(account.getDepositSeenAt()).isNotNull();
            assertThat(account.getCheckRequestedAt()).as("새 웹훅 요청을 잃지 않는다").isEqualTo(newRequest);
        }

        @Test
        @DisplayName("F3 — 입금 대기 주문 + 웹훅 확인 요청, 토스 조회 거절(4xx) → 아무것도 바꾸지 않음(우리 주문·우리 Payment WAITING_FOR_DEPOSIT, 재고 3), 확인 요청 남음(다음 회차에 다시 봄), PG 실패로 세지 않음(pgFailures 0, 건너뜀 1건), 토스 조회 1번")
        void lookupRejectKeepsCheckRequest() {
            // given
            Product product = saveProduct();
            Order order = waitingOrder(product);
            LocalDateTime requestedAt = minutesAgo(1);
            requestCheck(order, requestedAt);
            fakePaymentClient.willRejectLookup();

            // when
            ReconciliationRoundResult result = reconciliationFacade.reconcileDeposits();

            // then
            PaymentVirtualAccount account = account(order);
            assertThat(account.getCheckRequestedAt()).as("조회 거절이면 남긴다").isEqualTo(requestedAt);
            assertThat(account.getDepositSeenAt()).isNull();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
            assertThat(stock(product)).isEqualTo(3);
            assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
            assertThat(result.targets()).isEqualTo(1);
            assertThat(result.pgFailures()).as("거절은 다시 보내도 같아 일시 실패로 세지 않는다").isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.applied()).isZero();
            assertThat(result.errors()).isZero();
        }
    }

    // ---- 대상 상태 만들기 ----

    /** 가상계좌 승인 → 주문·결제 WAITING_FOR_DEPOSIT, 계좌 행(기한 지금 + 23시간), 재고 3 */
    private Order waitingOrder(Product product) {
        Order order = orderRepository.save(Order.create(100L, List.of(new OrderLine(product, QUANTITY))));
        fakePaymentClient.willIssueVirtualAccount(new PgVirtualAccount("20", "X6000000000000",
                LocalDateTime.now().plusHours(23).withNano(0), "secret-" + order.getId()));
        approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.VIRTUAL_ACCOUNT);
        fakePaymentClient.reset();
        return order;
    }

    /** 상품 2개 주문(A × 2, B × 1)을 가상계좌로 승인 → 주문·결제 WAITING_FOR_DEPOSIT, 계좌 행(기한 지금 + 23시간), 재고 A 3·B 4 */
    private Order twoProductWaitingOrder(Product productA, Product productB) {
        Order order = orderRepository.save(Order.create(100L,
                List.of(new OrderLine(productA, QUANTITY), new OrderLine(productB, 1))));
        fakePaymentClient.willIssueVirtualAccount(new PgVirtualAccount("20", "X6000000000001",
                LocalDateTime.now().plusHours(23).withNano(0), "secret-" + order.getId()));
        approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        fakePaymentClient.reset();
        return order;
    }

    /** 입금 대사로 입금이 확정된 주문: 주문 PAID, 결제 APPROVED, 재고 3 */
    private Order paidVirtualAccountOrder(Product product) {
        Order order = waitingOrder(product);
        seeDeposit(order, minutesAgo(6));
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));
        reconciliationFacade.reconcileDeposits();
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.PAID);
        fakePaymentClient.reset();
        return order;
    }

    /** 입금 대사로 입금 기한이 만료된 주문: 주문·결제 FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 5 */
    private Order expiredVirtualAccountOrder(Product product) {
        Order order = waitingOrder(product);
        setDueDate(order, minutesAgo(11));
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));
        reconciliationFacade.reconcileDeposits();
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.FAILED);
        fakePaymentClient.reset();
        return order;
    }

    private PgPaymentLookup lookup(PgPaymentStatus status) {
        return new PgPaymentLookup(status, SERVER_AMOUNT, PaymentMethod.VIRTUAL_ACCOUNT, null);
    }

    /** 조회 도중 웹훅이 확인 요청 시각을 새로 찍는 클라이언트. 조회 결과는 DONE(서버 금액). */
    private PaymentClient lookupWhileWebhookArrives(Long accountId, LocalDateTime newRequest) {
        return new PaymentClient() {
            @Override
            public PgApproveResult approve(PgApproveRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public PgCancelResult cancel(String paymentKey, String reason, String idempotencyKey,
                                         RefundReceiveAccount refundReceiveAccount) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<PgPaymentLookup> lookup(String paymentKey) {
                // 웹훅 API와 같은 한 컬럼 UPDATE. 트랜잭션 밖이라 JdbcTemplate으로 바로 커밋한다.
                jdbcTemplate.update("UPDATE payment_virtual_account SET check_requested_at = ? WHERE id = ?",
                        newRequest, accountId);
                return Optional.of(DepositReconciliationTest.this.lookup(PgPaymentStatus.DONE));
            }
        };
    }

    /** 시각은 DB 정밀도(마이크로초)에 맞춰 넣어 읽은 값과 그대로 비교할 수 있게 한다. */
    private LocalDateTime minutesAgo(int minutes) {
        return LocalDateTime.now().minusMinutes(minutes).truncatedTo(ChronoUnit.MICROS);
    }

    private void requestCheck(Order order, LocalDateTime at) {
        updateAccount(order, "check_requested_at", at);
    }

    private void seeDeposit(Order order, LocalDateTime at) {
        updateAccount(order, "deposit_seen_at", at);
    }

    private void setDueDate(Order order, LocalDateTime at) {
        updateAccount(order, "due_date", at);
    }

    private void updateAccount(Order order, String column, LocalDateTime value) {
        jdbcTemplate.update("UPDATE payment_virtual_account SET " + column + " = ? WHERE payment_id = ?",
                value, payment(order).getId());
    }

    private Product saveProduct() {
        return productRepository.save(Product.create("키보드", PRICE, STOCK));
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

    private PaymentVirtualAccount account(Order order) {
        return virtualAccountRepository.findByPaymentId(payment(order).getId()).orElseThrow();
    }
}
