package com.payment.payment.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import javax.sql.DataSource;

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
import com.payment.payment.dto.DepositCallbackRequest;
import com.payment.payment.service.VirtualAccountWebhookService;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 가상계좌 입금 웹훅(DEPOSIT_CALLBACK) 수신을 실제 MySQL로 검증한다. (phase-05 5-4 5단계)
 * 웹훅은 secret 비교 후 check_requested_at만 찍고 200이다. 주문·결제 상태와 다른 컬럼은 바꾸지 않는다.
 * 시나리오는 모두 상품 1 × 재고 5, 수량 2로 만든 주문 하나다.
 */
@AutoConfigureMockMvc
class TossWebhookControllerTest extends IntegrationTestSupport {

    private static final String URL = "/api/webhooks/toss/deposit-callback";
    private static final String SECRET = "secret-1";
    private static final LocalDateTime DUE_DATE = LocalDateTime.of(2026, 12, 13, 10, 0);
    private static final LocalDateTime OLD_REQUEST = LocalDateTime.of(2026, 12, 12, 9, 0);

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ProductRepository productRepository;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    PaymentRepository paymentRepository;

    @Autowired
    PaymentVirtualAccountRepository virtualAccountRepository;

    @Autowired
    VirtualAccountWebhookService webhookService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    DataSource dataSource;

    @Autowired
    TransactionTemplate transactionTemplate;

    @AfterEach
    void cleanUp() {
        virtualAccountRepository.deleteAllInBatch();
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("secret이 저장값과 같으면 200이고 check_requested_at만 찍힌다. 주문·결제 상태와 deposit_seen_at은 그대로다")
    void matchingSecretMarksCheckRequested() throws Exception {
        // given
        Fixture fixture = saveVirtualAccountOrder(SECRET);
        LocalDateTime before = LocalDateTime.now().minusSeconds(1);

        // when
        callback(fixture.orderNo(), SECRET, "DONE").andExpect(status().isOk());

        // then
        PaymentVirtualAccount account = account(fixture);
        assertThat(account.getCheckRequestedAt()).isAfter(before);
        assertThat(account.getDepositSeenAt()).isNull();
        assertThat(orderRepository.findById(fixture.orderId()).orElseThrow().getStatus())
                .as("웹훅은 주문 상태를 바꾸지 않는다").isEqualTo(OrderStatus.PENDING);
        assertThat(paymentRepository.findById(fixture.paymentId()).orElseThrow().getStatus())
                .as("웹훅은 결제 상태를 바꾸지 않는다").isEqualTo(PaymentStatus.REQUESTED);
    }

    @Test
    @DisplayName("secret이 다르거나 빈 문자열(\"\")이거나 없으면 200이지만 check_requested_at을 찍지 않는다")
    void mismatchedSecretIsIgnored() throws Exception {
        // given
        Fixture fixture = saveVirtualAccountOrder(SECRET);

        // when
        callback(fixture.orderNo(), "forged", "DONE").andExpect(status().isOk());
        callback(fixture.orderNo(), null, "DONE").andExpect(status().isOk());
        callback(fixture.orderNo(), "", "DONE").andExpect(status().isOk());

        // then
        assertThat(account(fixture).getCheckRequestedAt()).isNull();
    }

    @Test
    @DisplayName("승인 응답을 놓쳐 secret이 NULL인 계좌는 비교를 건너뛰고 check_requested_at을 찍는다")
    void nullStoredSecretSkipsComparison() throws Exception {
        // given
        Fixture fixture = saveVirtualAccountOrder(null);
        LocalDateTime before = LocalDateTime.now().minusSeconds(1);

        // when
        callback(fixture.orderNo(), "anything", "DONE").andExpect(status().isOk());

        // then
        assertThat(account(fixture).getCheckRequestedAt()).isAfter(before);
    }

    @Test
    @DisplayName("없는 주문번호, 카드 결제 주문(계좌 행 없음), 계좌 발급 전 가상계좌 주문(우리 Payment REQUESTED, 계좌 행 없음)은 200이고 아무 계좌 행도 생기거나 바뀌지 않는다")
    void unknownTargetIsIgnored() throws Exception {
        // given
        Fixture vaOrder = saveVirtualAccountOrder(SECRET);
        Order cardOrder = saveOrder();
        paymentRepository.save(Payment.request(cardOrder.getId(), "key-card", "pk-card", 20_000L, PaymentMethod.CARD));
        Order beforeIssueOrder = saveOrder();
        Payment beforeIssuePayment = paymentRepository.save(Payment.request(beforeIssueOrder.getId(), "key-va-before",
                "pk-va-before", 20_000L, PaymentMethod.VIRTUAL_ACCOUNT));

        // when
        callback("00000000-0000-0000-0000-000000000000", SECRET, "DONE").andExpect(status().isOk());
        callback(cardOrder.getOrderNo(), SECRET, "DONE").andExpect(status().isOk());
        callback(beforeIssueOrder.getOrderNo(), SECRET, "DONE").andExpect(status().isOk());

        // then
        assertThat(virtualAccountRepository.count()).isEqualTo(1);
        assertThat(account(vaOrder).getCheckRequestedAt()).isNull();
        assertThat(virtualAccountRepository.findByPaymentId(beforeIssuePayment.getId()))
                .as("계좌 발급 전 가상계좌 주문에 계좌 행을 만들지 않는다").isEmpty();
        assertThat(paymentRepository.findById(beforeIssuePayment.getId()).orElseThrow().getStatus())
                .as("웹훅은 우리 Payment 상태를 바꾸지 않는다").isEqualTo(PaymentStatus.REQUESTED);
    }

    @Test
    @DisplayName("같은 웹훅이 다시 오면 check_requested_at을 새 시각으로 덮어쓴다 (본문 status는 보지 않는다)")
    void resentWebhookOverwritesRequestedAt() throws Exception {
        // given
        Fixture fixture = saveVirtualAccountOrder(SECRET);
        jdbcTemplate.update("UPDATE payment_virtual_account SET check_requested_at = ? WHERE id = ?",
                Timestamp.valueOf(OLD_REQUEST), fixture.accountId());

        // when
        callback(fixture.orderNo(), SECRET, "WAITING_FOR_DEPOSIT").andExpect(status().isOk());

        // then
        assertThat(account(fixture).getCheckRequestedAt()).isAfter(OLD_REQUEST);
    }

    @Test
    @DisplayName("orderId가 없으면 400이다")
    void missingOrderIdIsBadRequest() throws Exception {
        // when // then
        mockMvc.perform(post(URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"secret": "secret-1", "status": "DONE"}
                                """))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest(name = "orderId={0}")
    @NullSource
    @ValueSource(strings = {"", "   "})
    @DisplayName("orderId가 null·빈 문자열·공백이면 400이고 계좌 행의 check_requested_at을 찍지 않는다")
    void blankOrderIdIsBadRequest(String invalidOrderId) throws Exception {
        // given
        Fixture fixture = saveVirtualAccountOrder(SECRET);
        String orderIdJson = invalidOrderId == null ? "null" : "\"" + invalidOrderId + "\"";

        // when
        ResultActions result = mockMvc.perform(post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"secret": "secret-1", "status": "DONE", "orderId": %s}
                        """.formatted(orderIdJson)));

        // then
        result.andExpect(status().isBadRequest());
        assertThat(account(fixture).getCheckRequestedAt()).isNull();
    }

    /**
     * 웹훅이 계좌 행을 읽은 뒤, 찍기 전에 입금 대사가 deposit_seen_at을 커밋하는 순서다.
     * 더티 체킹(행 전체 UPDATE)이면 웹훅이 읽었던 NULL로 덮어써 확정 대기 5분이 다시 시작된다.
     * 한 컬럼 UPDATE는 다른 커넥션이 쓴 deposit_seen_at을 남긴다.
     */
    @Test
    @DisplayName("웹훅이 계좌 행을 읽은 뒤 다른 트랜잭션이 deposit_seen_at을 커밋해도 웹훅은 그 값을 지우지 않는다")
    void webhookDoesNotOverwriteDepositSeenAt() {
        // given
        Fixture fixture = saveVirtualAccountOrder(SECRET);
        LocalDateTime depositSeenAt = LocalDateTime.of(2026, 12, 12, 14, 0, 30);
        LocalDateTime before = LocalDateTime.now().minusSeconds(1);

        // when
        transactionTemplate.executeWithoutResult(tx -> {
            // 웹훅 트랜잭션이 deposit_seen_at = NULL인 계좌 행을 영속성 컨텍스트에 올린다
            virtualAccountRepository.findByOrderNo(fixture.orderNo()).orElseThrow();
            // 그 사이 입금 대사(다른 커넥션)가 deposit_seen_at을 커밋한다
            commitDepositSeenAtOnAnotherConnection(fixture.accountId(), depositSeenAt);
            // 같은 트랜잭션 안에서 웹훅 처리
            webhookService.requestDepositCheck(new DepositCallbackRequest(fixture.orderNo(), SECRET, "DONE", "tx-1", null));
        });

        // then
        PaymentVirtualAccount account = account(fixture);
        assertThat(account.getCheckRequestedAt()).isNotNull();
        assertThat(account.getDepositSeenAt()).isEqualTo(depositSeenAt);
        assertThat(account.getCheckRequestedAt()).as("웹훅 처리 시각으로 찍힌다").isAfter(before);
        assertThat(account.getSecret()).as("한 컬럼 UPDATE는 secret을 건드리지 않는다").isEqualTo(SECRET);
    }

    private void commitDepositSeenAtOnAnotherConnection(Long accountId, LocalDateTime depositSeenAt) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE payment_virtual_account SET deposit_seen_at = ? WHERE id = ?")) {
            connection.setAutoCommit(true);
            statement.setTimestamp(1, Timestamp.valueOf(depositSeenAt));
            statement.setLong(2, accountId);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ResultActions callback(String orderNo, String secret, String status) throws Exception {
        String secretJson = secret == null ? "null" : "\"" + secret + "\"";
        return mockMvc.perform(post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"createdAt": "2026-12-12T14:00:00.000000", "secret": %s, "status": "%s",
                         "transactionKey": "tx-1", "orderId": "%s"}
                        """.formatted(secretJson, status, orderNo)));
    }

    private Fixture saveVirtualAccountOrder(String secret) {
        Order order = saveOrder();
        Payment payment = paymentRepository.save(
                Payment.request(order.getId(), "key-" + order.getId(), "pk-" + order.getId(), 20_000L,
                        PaymentMethod.VIRTUAL_ACCOUNT));
        PaymentVirtualAccount account = virtualAccountRepository.save(
                PaymentVirtualAccount.issue(payment.getId(), "20", "X6000000000000", DUE_DATE, secret));
        return new Fixture(order.getId(), order.getOrderNo(), payment.getId(), account.getId());
    }

    private Order saveOrder() {
        Product product = productRepository.save(Product.create("키보드", 10_000L, 5));
        return orderRepository.save(Order.create(100L, List.of(new OrderLine(product, 2))));
    }

    private PaymentVirtualAccount account(Fixture fixture) {
        return virtualAccountRepository.findById(fixture.accountId()).orElseThrow();
    }

    private record Fixture(Long orderId, String orderNo, Long paymentId, Long accountId) {
    }
}
