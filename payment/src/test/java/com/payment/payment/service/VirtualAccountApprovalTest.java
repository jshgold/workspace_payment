package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.LocalDateTime;
import java.util.List;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentDeclinedException;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.domain.PgVirtualAccount;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.dto.VirtualAccountResponse;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 승인 응답이 가상계좌 발급(WAITING_FOR_DEPOSIT)일 때의 반영을 실제 MySQL과 가짜 PG로 검증한다. (phase-05 5-4 3단계)
 * 시나리오는 모두 상품 1 × 재고 5, 수량 2(20,000원)다.
 */
class VirtualAccountApprovalTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;
    private static final int QUANTITY = 2;
    private static final long AMOUNT = PRICE * QUANTITY;
    private static final PgVirtualAccount ISSUED =
            new PgVirtualAccount("20", "X6000000000000", LocalDateTime.of(2026, 12, 5, 10, 0), "secret-1");

    @Autowired
    ProductRepository productRepository;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    PaymentRepository paymentRepository;

    @Autowired
    PaymentVirtualAccountRepository virtualAccountRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    FakePaymentClient fakePaymentClient;

    @Autowired
    PessimisticLockPaymentStateService stateService;

    @Autowired
    TransactionTemplate transactionTemplate;

    PaymentFacade paymentFacade;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
        paymentFacade = new PaymentFacade(stateService, fakePaymentClient);
    }

    @AfterEach
    void cleanUp() {
        virtualAccountRepository.deleteAllInBatch();
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @Test
    @DisplayName("PG가 가상계좌를 발급하면 주문·결제 시도는 WAITING_FOR_DEPOSIT, 계좌(secret 포함)가 기록되고, 재고는 쥔 채로 남으며 응답에 입금할 계좌를 담는다")
    void issueVirtualAccount() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willIssueVirtualAccount(ISSUED);

        // when
        PaymentResponse response = approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT);

        // then
        assertThat(response.orderStatus()).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(response.paymentStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(response.virtualAccount())
                .isEqualTo(new VirtualAccountResponse("20", "X6000000000000", LocalDateTime.of(2026, 12, 5, 10, 0)));

        assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(payment.getMethod()).isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(payment.getApprovedAmount()).as("가상계좌의 승인 금액은 입금이 확정될 때 남긴다").isNull();
        assertThat(payment.getFailureCode()).isNull();

        PaymentVirtualAccount account = virtualAccountRepository.findByPaymentId(payment.getId()).orElseThrow();
        assertThat(account.getBankCode()).isEqualTo("20");
        assertThat(account.getAccountNumber()).isEqualTo("X6000000000000");
        assertThat(account.getDueDate()).isEqualTo(LocalDateTime.of(2026, 12, 5, 10, 0));
        assertThat(account.getSecret()).isEqualTo("secret-1");
        assertThat(account.getCheckRequestedAt()).isNull();
        assertThat(account.getDepositSeenAt()).isNull();

        assertThat(stock(product)).as("입금 대기 동안 재고를 쥐고 있다").isEqualTo(5 - QUANTITY);
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
    }

    @Test
    @DisplayName("가상계좌가 발급된 주문을 같은 키로 재요청하면 PG를 다시 부르지 않고 첫 응답과 같은 계좌를 돌려준다")
    void replayReturnsSameVirtualAccount() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willIssueVirtualAccount(ISSUED);
        PaymentResponse first = approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT);

        // when
        PaymentResponse resent = approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT);

        // then
        assertThat(resent).isEqualTo(first);
        assertThat(resent.virtualAccount()).isNotNull();
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
        assertThat(virtualAccountRepository.count()).isEqualTo(1);
        assertThat(stock(product)).isEqualTo(5 - QUANTITY);
    }

    @Test
    @DisplayName("가상계좌가 발급된 주문에 새 키로 결제를 시작하면 '처리 중'으로 거절하고 PG를 부르지 않으며, 우리 주문 WAITING_FOR_DEPOSIT·계좌 1건·재고는 그대로다")
    void newKeyOnWaitingForDepositIsInProgress() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willIssueVirtualAccount(ISSUED);
        approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT);

        // when // then
        assertThatThrownBy(() -> approve(order, "key-2", PaymentMethod.VIRTUAL_ACCOUNT))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS));
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
        assertThat(paymentRepository.count()).isEqualTo(1);
        assertThat(orderStatus(order)).as("우리 주문 WAITING_FOR_DEPOSIT 그대로").isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(payment(order).getStatus()).as("우리 Payment WAITING_FOR_DEPOSIT 그대로")
                .isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(virtualAccountRepository.count()).as("계좌 기록은 첫 발급 1건뿐").isEqualTo(1);
        assertThat(stock(product)).as("재고는 첫 시도가 쥔 그대로").isEqualTo(5 - QUANTITY);
    }

    @Test
    @DisplayName("발급된 가상계좌의 금액이 서버 금액과 다르면 보상 취소하고, 주문·결제 시도는 FAILED(PAYMENT_AMOUNT_MISMATCH, approved_amount=토스 금액), 계좌는 기록하지 않으며 재고는 복구되고, 같은 키 재요청은 같은 실패를 받고 토스를 다시 부르지 않는다")
    void amountMismatchCompensates() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willApproveWithAmount(1L);      // 승인 금액을 1원으로 바꾸고
        fakePaymentClient.willIssueVirtualAccount(ISSUED); // 그 금액으로 가상계좌를 발급한다 (시나리오는 나중 설정이 이긴다)

        // when // then
        assertThatThrownBy(() -> approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH));
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH.name());
        assertThat(virtualAccountRepository.count()).isZero();
        assertThat(stock(product)).isEqualTo(5);
        assertThat(payment.getApprovedAmount()).as("토스가 발급한 금액(1원)을 남긴다").isEqualTo(1L);
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);

        // when: 같은 키로 재요청
        Throwable resent = catchThrowable(() -> approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT));

        // then: 저장된 실패를 그대로 돌려주고 토스를 다시 부르지 않는다
        assertThat(resent).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH));
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
        assertThat(fakePaymentClient.cancelCallCount()).isEqualTo(1);
        assertThat(stock(product)).isEqualTo(5);
    }

    @Test
    @DisplayName("가상계좌 발급 후 반영이 실패하면 보상 취소하지 않고 PAYMENT_UNKNOWN / UNKNOWN(사유·승인 금액 없음)으로 남겨 대사에 맡기며, 계좌는 없고 재고는 쥐고, 같은 키 재요청은 '처리 중'을 받는다")
    void issueFailureLeavesUnknown() {
        // given: 반영 트랜잭션만 실패한다 (결과 모름 기록은 실제 상태 서비스로 남긴다)
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willIssueVirtualAccount(ISSUED);
        PaymentFacade facade = new PaymentFacade(issueFails(stateService), fakePaymentClient);

        // when
        Throwable first = catchThrowable(() -> facade.approve(
                order.getId(), "key-1", AMOUNT, "payment-key-1", PaymentMethod.VIRTUAL_ACCOUNT));
        Throwable resent = catchThrowable(() -> facade.approve(
                order.getId(), "key-1", AMOUNT, "payment-key-1", PaymentMethod.VIRTUAL_ACCOUNT));

        // then
        assertThat(first).isInstanceOf(IllegalStateException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(payment.getFailureCode()).isNull();
        assertThat(payment.getApprovedAmount()).isNull();
        assertThat(virtualAccountRepository.count()).isZero();
        assertThat(stock(product)).isEqualTo(5 - QUANTITY);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
        assertThat(resent).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS));
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("요청은 CARD였는데 토스가 가상계좌를 발급하면 결제수단을 VIRTUAL_ACCOUNT로 고치고 정상적으로 입금 대기로 반영한다 (응답에 우리 Payment WAITING_FOR_DEPOSIT·계좌, 계좌 행에 은행·번호·기한·secret)")
    void requestedCardButVirtualAccountIssued() {
        // given: 프론트에 고정값 CARD가 남은 버그
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willIssueVirtualAccount(ISSUED);

        // when
        PaymentResponse response = approve(order, "key-1", PaymentMethod.CARD);

        // then
        assertThat(response.orderStatus()).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        Payment payment = payment(order);
        assertThat(payment.getMethod()).isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(virtualAccountRepository.findByPaymentId(payment.getId())).isPresent();

        assertThat(response.paymentStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(response.virtualAccount())
                .isEqualTo(new VirtualAccountResponse("20", "X6000000000000", LocalDateTime.of(2026, 12, 5, 10, 0)));
        PaymentVirtualAccount account = virtualAccountRepository.findByPaymentId(payment.getId()).orElseThrow();
        assertThat(account.getBankCode()).isEqualTo("20");
        assertThat(account.getAccountNumber()).isEqualTo("X6000000000000");
        assertThat(account.getDueDate()).isEqualTo(LocalDateTime.of(2026, 12, 5, 10, 0));
        assertThat(account.getSecret()).isEqualTo("secret-1");
    }

    @Test
    @DisplayName("요청은 VIRTUAL_ACCOUNT였는데 토스가 카드로 승인하면 결제수단을 CARD로 고치고 정상적으로 PAID로 반영한다")
    void requestedVirtualAccountButCardApproved() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);

        // when
        PaymentResponse response = approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT);

        // then
        assertThat(response.orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(response.virtualAccount()).isNull();
        Payment payment = payment(order);
        assertThat(payment.getMethod()).isEqualTo(PaymentMethod.CARD);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(virtualAccountRepository.count()).isZero();
    }

    @Test
    @DisplayName("이미 WAITING_FOR_DEPOSIT인 주문에 발급 반영이 한 번 더 와도 계좌 기록·Payment는 하나이고 같은 계좌를 돌려준다")
    void duplicateIssueIsIgnored() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        stateService.startPaying(new StartPayingCommand(
                order.getId(), "key-1", AMOUNT, "payment-key-1", PaymentMethod.VIRTUAL_ACCOUNT));
        PgApproveResult issued = PgApproveResult.waitingForDeposit(
                "payment-key-1", AMOUNT, PaymentMethod.VIRTUAL_ACCOUNT, ISSUED);

        // when
        PaymentResponse first = stateService.issueVirtualAccount(order.getId(), issued);
        PaymentResponse second = stateService.issueVirtualAccount(order.getId(), issued);

        // then
        assertThat(second).isEqualTo(first);
        assertThat(virtualAccountRepository.count()).isEqualTo(1);
        assertThat(stock(product)).isEqualTo(5 - QUANTITY);
        assertThat(first.virtualAccount())
                .isEqualTo(new VirtualAccountResponse("20", "X6000000000000", LocalDateTime.of(2026, 12, 5, 10, 0)));
        assertThat(paymentRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("가상계좌 결제(상품 1 × 재고 5, 수량 2)를 토스가 거절하면 우리 주문·Payment FAILED(PAYMENT_DECLINED, method=VIRTUAL_ACCOUNT), 계좌 없음, 재고 복구이고, 같은 키 재요청은 같은 실패를 받고 토스를 다시 부르지 않는다")
    void virtualAccountDeclined() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        fakePaymentClient.willDecline("한도 초과");

        // when
        Throwable first = catchThrowable(() -> approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT));
        Throwable resent = catchThrowable(() -> approve(order, "key-1", PaymentMethod.VIRTUAL_ACCOUNT));

        // then
        assertThat(first).isInstanceOf(PaymentDeclinedException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.PAYMENT_DECLINED.name());
        assertThat(payment.getMethod()).isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(payment.getApprovedAmount()).isNull();
        assertThat(virtualAccountRepository.count()).isZero();
        assertThat(stock(product)).as("실패로 확정되면 재고를 복구한다").isEqualTo(5);
        assertThat(resent).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_DECLINED));
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
        assertThat(fakePaymentClient.cancelCallCount()).isZero();
    }

    @Test
    @DisplayName("가상계좌 발급 반영 트랜잭션이 롤백되면 우리 주문 PAYING·Payment REQUESTED 그대로이고 계좌 행도 남지 않는다 (전이와 계좌 기록이 한 트랜잭션)")
    void issueRollbackLeavesNoTransitionAndNoAccount() {
        // given
        Product product = saveProduct(5);
        Order order = saveOrder(product);
        stateService.startPaying(new StartPayingCommand(
                order.getId(), "key-1", AMOUNT, "payment-key-1", PaymentMethod.VIRTUAL_ACCOUNT));
        PgApproveResult issued = PgApproveResult.waitingForDeposit(
                "payment-key-1", AMOUNT, PaymentMethod.VIRTUAL_ACCOUNT, ISSUED);

        // when
        transactionTemplate.executeWithoutResult(status -> {
            stateService.issueVirtualAccount(order.getId(), issued);
            status.setRollbackOnly();
        });

        // then
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYING);
        Payment payment = payment(order);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REQUESTED);
        assertThat(virtualAccountRepository.count()).isZero();
        assertThat(stock(product)).as("결제 시작이 차감한 재고는 그대로").isEqualTo(5 - QUANTITY);
    }

    private PaymentResponse approve(Order order, String idempotencyKey, PaymentMethod method) {
        return paymentFacade.approve(order.getId(), idempotencyKey, AMOUNT, "payment-key-1", method);
    }

    /** 가상계좌 발급 반영만 실패하고 나머지는 실제 상태 서비스로 기록하는 상태 서비스. */
    private PaymentStateService issueFails(PaymentStateService delegate) {
        return new PaymentStateService() {
            @Override
            public StartPayingResult startPaying(StartPayingCommand command) {
                return delegate.startPaying(command);
            }

            @Override
            public PaymentResponse complete(Long orderId, PgApproveResult approveResult) {
                return delegate.complete(orderId, approveResult);
            }

            @Override
            public PaymentResponse issueVirtualAccount(Long orderId, PgApproveResult approveResult) {
                throw new IllegalStateException("발급 반영 실패 (테스트)");
            }

            @Override
            public void fail(Long orderId, ErrorCode failureCode, Long approvedAmount) {
                delegate.fail(orderId, failureCode, approvedAmount);
            }

            @Override
            public void markUnknown(Long orderId, ErrorCode reason, Long approvedAmount) {
                delegate.markUnknown(orderId, reason, approvedAmount);
            }
        };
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

    private Payment payment(Order order) {
        return paymentRepository.findByOrderId(order.getId()).orElseThrow();
    }

    private OrderStatus orderStatus(Order order) {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }
}
