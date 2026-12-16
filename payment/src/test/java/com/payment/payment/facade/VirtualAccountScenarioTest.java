package com.payment.payment.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.PgPaymentLookup;
import com.payment.payment.domain.PgPaymentStatus;
import com.payment.payment.domain.PgVirtualAccount;
import com.payment.payment.dto.ReconciliationRoundResult;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.payment.service.PessimisticLockPaymentStateService;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.product.domain.ProductStatus;
import com.payment.support.IntegrationTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * phase-05 5-4 9단계 완료 조건: 가상계좌의 발급부터 끝까지를 한 흐름으로 잇는 시나리오 테스트.
 * <p>
 * 단계별 테스트(VirtualAccountApprovalTest, TossWebhookControllerTest, DepositReconciliationTest)는 한 단계만 본다.
 * 여기서는 승인(가짜 PG 계좌 발급) → 웹훅 API(MockMvc) → 입금 대사 회차를 차례로 부르고, 단계 사이의 상태가
 * 다음 단계로 제대로 넘어가는지 본다.
 * <p>
 * 조건: 상품 가격 10,000원, 재고 5, 주문 수량 2 (서버 금액 20,000원, 발급 후 재고 3). 가짜 PG.
 * 시간 경과는 계좌 행의 시각 컬럼(deposit_seen_at, due_date)을 과거로 옮겨 만든다.
 * 설정값: 입금 확정 대기 5분, 만료 여유 10분 (application.yaml 기본값).
 */
@AutoConfigureMockMvc
class VirtualAccountScenarioTest extends IntegrationTestSupport {

    private static final String WEBHOOK_URL = "/api/webhooks/toss/deposit-callback";
    private static final long PRICE = 10_000L;
    private static final int STOCK = 5;
    private static final int QUANTITY = 2;
    private static final long SERVER_AMOUNT = PRICE * QUANTITY;

    @Autowired
    private MockMvc mockMvc;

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
    private PaymentReconciliationFacade reconciliationFacade;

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

    @Test
    @DisplayName("V1 발급 → 웹훅 → PAID: 상품 1 × 재고 5, 수량 2. 가상계좌 발급(우리 주문 WAITING_FOR_DEPOSIT, 재고 3) → 입금 웹훅(secret 일치) → 대사 1회차 토스 결제 DONE(처음 봄, 우리 주문 WAITING_FOR_DEPOSIT 유지) → 5분 경과 → 대사 2회차 토스 결제 DONE → 우리 주문 PAID, 우리 Payment APPROVED + 승인 금액 20,000, 재고 3, 토스 조회 2번")
    void issueWebhookThenPaid() throws Exception {
        // given: 발급
        Product product = saveProduct();
        Order order = issueVirtualAccount(product);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(stock(product)).as("선차감").isEqualTo(3);

        // when: 입금 웹훅
        webhook(order, secretOf(order)).andExpect(status().isOk());

        // then: 웹훅은 확인 요청만 찍는다
        assertThat(account(order).getCheckRequestedAt()).isNotNull();
        assertThat(orderStatus(order)).as("웹훅은 우리 주문 상태를 바꾸지 않는다").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);

        // when: 대사 1회차 (토스 결제 DONE을 처음 봄)
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));
        ReconciliationRoundResult first = reconciliationFacade.reconcileDeposits();

        // then: 확정 대기 시작
        PaymentVirtualAccount afterFirst = account(order);
        assertThat(afterFirst.getDepositSeenAt()).as("확정 대기 시작").isNotNull();
        assertThat(afterFirst.getCheckRequestedAt()).as("조회했으니 확인 요청은 지워진다").isNull();
        assertThat(orderStatus(order)).as("처음 본 토스 결제 DONE으로는 우리 주문이 PAID가 되지 않는다")
                .isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(first.applied()).isZero();

        // when: 확정 대기 시간 안의 회차는 조회하지 않는다
        ReconciliationRoundResult waiting = reconciliationFacade.reconcileDeposits();
        assertThat(waiting.targets()).as("확정 대기 중에는 대상이 아니다").isZero();

        // when: 5분 경과 후 대사 2회차
        moveDepositSeenAt(order, minutesAgo(6));
        ReconciliationRoundResult second = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(second.applied()).isEqualTo(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payment.getApprovedAmount()).as("가상계좌의 승인 금액은 입금 확정 때 채운다").isEqualTo(SERVER_AMOUNT);
        assertThat(stock(product)).as("→ PAID는 재고를 건드리지 않는다").isEqualTo(3);
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("V2 입금 기한 만료: 상품 1 × 재고 5, 수량 2. 가상계좌 발급 후 입금·웹훅 없음 → 기한 전 회차는 대상 아님(토스 조회 0번) → 기한 + 11분 경과 → 대사 토스 결제 WAITING_FOR_DEPOSIT → 우리 주문 FAILED, 우리 Payment FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 5로 복구, 토스 조회 1번")
    void dueDatePassedThenFailed() {
        // given: 발급
        Product product = saveProduct();
        Order order = issueVirtualAccount(product);
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(payment(order).getStatus()).as("준비 확인").isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(stock(product)).as("선차감").isEqualTo(3);

        // when: 기한 전 회차
        ReconciliationRoundResult beforeDue = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(beforeDue.targets()).as("확인 요청도, 확정 대기도, 기한 경과도 없으면 대상이 아니다").isZero();
        assertThat(fakePaymentClient.lookupCallCount()).isZero();

        // when: 기한 + 여유 10분 경과
        moveDueDate(order, minutesAgo(11));
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));
        ReconciliationRoundResult afterDue = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(afterDue.targets()).isEqualTo(1);
        assertThat(afterDue.applied()).isEqualTo(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
        assertThat(stock(product)).as("입금 기한 만료는 재고를 복구한다").isEqualTo(5);
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);

        // when: 그 뒤 회차
        ReconciliationRoundResult afterFailed = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(afterFailed.targets()).as("우리 주문 FAILED는 웹훅 없이는 다시 대상이 되지 않는다").isZero();
        assertThat(stock(product)).as("재고를 두 번 복구하지 않는다").isEqualTo(5);
        assertThat(fakePaymentClient.lookupCallCount()).as("만료 뒤 회차는 토스를 다시 조회하지 않는다").isEqualTo(1);
    }

    @Test
    @DisplayName("V3 웹훅 재전송: 상품 1 × 재고 5, 수량 2. 발급 → 같은 입금 웹훅 3번 → 대사 1회차 토스 조회 1번(재전송이 조회를 늘리지 않음) → 5분 경과 → 우리 주문 PAID → 같은 웹훅 또 재전송(200) → 대사 토스 결제 DONE → 우리 주문 PAID·우리 Payment APPROVED 그대로, 재고 3, 확인 요청 지워짐, 토스 조회 누적 3번")
    void resentWebhookDoesNotDoubleProcess() throws Exception {
        // given: 발급
        Product product = saveProduct();
        Order order = issueVirtualAccount(product);
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(stock(product)).as("선차감").isEqualTo(3);
        String secret = secretOf(order);

        // when: 같은 웹훅 3번
        for (int i = 0; i < 3; i++) {
            webhook(order, secret).andExpect(status().isOk());
        }
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));
        ReconciliationRoundResult first = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(first.targets()).as("재전송은 확인 요청 시각을 덮어쓸 뿐 대상은 하나").isEqualTo(1);
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
        assertThat(account(order).getCheckRequestedAt()).isNull();

        // when: 5분 경과 → PAID
        moveDepositSeenAt(order, minutesAgo(6));
        reconciliationFacade.reconcileDeposits();
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(2);

        // when: PAID 뒤에 같은 웹훅 재전송
        webhook(order, secret).andExpect(status().isOk());
        assertThat(account(order).getCheckRequestedAt()).as("우리 주문 PAID에도 찍는다(대상 선택은 대사가 한다)").isNotNull();
        ReconciliationRoundResult afterPaid = reconciliationFacade.reconcileDeposits();

        // then: 다시 처리하지 않는다
        assertThat(afterPaid.targets()).as("우리 주문 PAID도 웹훅이 오면 대상이다").isEqualTo(1);
        assertThat(afterPaid.applied()).isZero();
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payment.getApprovedAmount()).isEqualTo(SERVER_AMOUNT);
        assertThat(stock(product)).isEqualTo(3);
        assertThat(account(order).getCheckRequestedAt()).as("조회했으니 지워진다").isNull();
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("V4 웹훅 유실 후 대사 확정: 상품 1 × 재고 5, 수량 2. 발급 후 입금됐지만 웹훅이 오지 않음 → 기한 전 회차는 대상 아님(토스 조회 0번) → 기한 + 11분 경과 → 대사 토스 결제 DONE(처음 봄) → 우리 주문 WAITING_FOR_DEPOSIT 유지, 재고 3 → 5분 경과 → 대사 토스 결제 DONE → 우리 주문 PAID, 우리 Payment APPROVED, 재고 3, 토스 조회 2번")
    void lostWebhookConfirmedByReconciliation() {
        // given: 발급, 웹훅 없음
        Product product = saveProduct();
        Order order = issueVirtualAccount(product);
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(stock(product)).as("선차감").isEqualTo(3);
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.DONE));

        // when: 기한 전 회차
        ReconciliationRoundResult beforeDue = reconciliationFacade.reconcileDeposits();

        // then: 웹훅이 없으면 기한까지는 입금을 알 방법이 없다
        assertThat(beforeDue.targets()).isZero();
        assertThat(fakePaymentClient.lookupCallCount()).isZero();

        // when: 기한 + 여유 10분 경과 (만료 판정 조회)
        moveDueDate(order, minutesAgo(11));
        ReconciliationRoundResult expiryCheck = reconciliationFacade.reconcileDeposits();

        // then: 만료 판정 대상이어도 토스 결제 DONE이면 FAILED로 닫지 않고 확정 대기를 시작한다
        assertThat(expiryCheck.targets()).as("만료 판정으로 처음 조회된다").isEqualTo(1);
        assertThat(expiryCheck.applied()).isZero();
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(account(order).getDepositSeenAt()).isNotNull();
        assertThat(stock(product)).as("입금이 확인됐으니 재고를 복구하지 않는다").isEqualTo(3);

        // when: 5분 경과
        moveDepositSeenAt(order, minutesAgo(6));
        ReconciliationRoundResult confirm = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(confirm.applied()).isEqualTo(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payment.getApprovedAmount()).isEqualTo(SERVER_AMOUNT);
        assertThat(stock(product)).isEqualTo(3);
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("V5 품절 상품의 입금 기한 만료: 상품 1 × 재고 2, 수량 2. 가상계좌 발급(우리 주문 WAITING_FOR_DEPOSIT, 재고 0, 상품 SOLD_OUT) → 웹훅 없음 → 기한 + 11분 경과 → 대사 토스 결제 WAITING_FOR_DEPOSIT → 우리 주문 FAILED, 우리 Payment FAILED + VIRTUAL_ACCOUNT_EXPIRED, 재고 2로 복구, 상품 ON_SALE로 복귀, 토스 조회 1번")
    void soldOutOrderExpiredRestoresStockAndOnSale() {
        // given: 재고 전부를 주문해 발급
        Product product = productRepository.save(Product.create("키보드", PRICE, QUANTITY));
        Order order = issueVirtualAccount(product);
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(stock(product)).as("선차감으로 재고 0").isZero();
        assertThat(productStatus(product)).as("재고 0이면 품절").isEqualTo(ProductStatus.SOLD_OUT);

        // when: 기한 + 여유 10분 경과
        moveDueDate(order, minutesAgo(11));
        fakePaymentClient.willLookup(lookup(PgPaymentStatus.WAITING_FOR_DEPOSIT));
        ReconciliationRoundResult afterDue = reconciliationFacade.reconcileDeposits();

        // then
        assertThat(afterDue.targets()).isEqualTo(1);
        assertThat(afterDue.applied()).isEqualTo(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
        assertThat(stock(product)).as("입금 기한 만료는 재고를 복구한다").isEqualTo(QUANTITY);
        assertThat(productStatus(product)).as("품절이었던 상품은 재고가 돌아오면 판매중으로 돌아간다").isEqualTo(ProductStatus.ON_SALE);
        assertThat(fakePaymentClient.lookupCallCount()).isEqualTo(1);
    }

    /** 가짜 PG가 가상계좌를 발급하는 실제 승인 흐름. 기한은 지금 + 23시간. */
    private Order issueVirtualAccount(Product product) {
        Order order = orderRepository.save(Order.create(100L, List.of(new OrderLine(product, QUANTITY))));
        fakePaymentClient.willIssueVirtualAccount(new PgVirtualAccount("20", "X6000000000000",
                LocalDateTime.now().plusHours(23).withNano(0), "secret-" + order.getId()));
        approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.VIRTUAL_ACCOUNT);
        fakePaymentClient.reset();
        return order;
    }

    private ResultActions webhook(Order order, String secret) throws Exception {
        String orderNo = orderRepository.findById(order.getId()).orElseThrow().getOrderNo();
        return mockMvc.perform(post(WEBHOOK_URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"createdAt": "2026-12-14T14:00:00.000000", "secret": "%s", "status": "DONE",
                         "transactionKey": "tx-1", "orderId": "%s"}
                        """.formatted(secret, orderNo)));
    }

    private String secretOf(Order order) {
        return account(order).getSecret();
    }

    private PgPaymentLookup lookup(PgPaymentStatus status) {
        return new PgPaymentLookup(status, SERVER_AMOUNT, PaymentMethod.VIRTUAL_ACCOUNT, null);
    }

    private LocalDateTime minutesAgo(int minutes) {
        return LocalDateTime.now().minusMinutes(minutes).truncatedTo(ChronoUnit.MICROS);
    }

    private void moveDepositSeenAt(Order order, LocalDateTime at) {
        updateAccount(order, "deposit_seen_at", at);
    }

    private void moveDueDate(Order order, LocalDateTime at) {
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

    private ProductStatus productStatus(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStatus();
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
