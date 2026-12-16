package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.facade.PgApproveCircuitBreaker;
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

/**
 * 승인 서킷 브레이커의 완료 조건(phase-05 5-5)을 실제 MySQL과 가짜 PG로 확인한다.
 * 가짜 PG가 계속 결과 모름을 주면 서킷이 열리고, 열려 있는 동안 새 승인은 토스를 부르지 않고 바로 거절되며
 * 우리 주문 PAYMENT_UNKNOWN·묶인 재고가 늘지 않는다. 회복 뒤 같은 주문·같은 키로 다시 누르면 결제된다.
 * <p>
 * 조건: 상품 가격 10,000원, 재고 100, 주문 7건 × 수량 2. 서킷 기준값은 운영값과 같고 열림 시간만 200ms로 줄였다.
 */
class PaymentCircuitBreakerIntegrationTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;
    private static final Duration OPEN_WAIT = Duration.ofMillis(200);

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService approveStateService;

    private PaymentFacade approveFacade;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
        PgApproveCircuitBreaker circuit = PgApproveCircuitBreaker.of(10, 5, 50, 3, OPEN_WAIT, 2, Duration.ofSeconds(1));
        approveFacade = new PaymentFacade(approveStateService, fakePaymentClient, circuit);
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
    @DisplayName("토스가 계속 결과 모름이면 5건 뒤 서킷이 열려, 6·7번째 주문은 토스 호출 없이 503으로 거절되고 우리 주문 PENDING·재고 그대로·Payment 없음으로 남는다 (PAYMENT_UNKNOWN 5건에서 늘지 않음)")
    void openCircuitStopsUnknownFromPilingUp() {
        // given
        Product product = saveProduct(100);
        List<Order> orders = saveOrders(product, 7);
        fakePaymentClient.willTimeout();

        // when
        List<Throwable> results = new ArrayList<>();
        for (Order order : orders) {
            results.add(catchThrowable(() -> approve(order)));
        }

        // then
        for (int i = 0; i < 5; i++) {
            assertThat(errorCode(results.get(i))).isEqualTo(ErrorCode.PAYMENT_TIMEOUT);
            assertThat(orderStatus(orders.get(i))).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
        }
        for (int i = 5; i < 7; i++) {
            assertThat(errorCode(results.get(i))).isEqualTo(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE);
            assertThat(orderStatus(orders.get(i))).isEqualTo(OrderStatus.PENDING);
            assertThat(paymentRepository.findByOrderId(orders.get(i).getId())).isEmpty();
        }
        assertThat(countOrders(OrderStatus.PAYMENT_UNKNOWN)).isEqualTo(5);
        assertThat(fakePaymentClient.approveCallCount()).as("5건 × (첫 호출 + 재시도), 열린 뒤 0").isEqualTo(10);
        assertThat(stock(product)).as("결과 모름 5건만 재고를 쥔다").isEqualTo(100 - 5 * 2);
    }

    @Test
    @DisplayName("서킷에 거절된 주문은 토스가 회복되고 열림 시간이 지난 뒤 같은 주문·같은 키로 다시 누르면 처음부터 진행돼 PAID가 된다 (우리 Payment APPROVED 1건)")
    void rejectedOrderCanRetryWithSameKeyAfterRecovery() throws InterruptedException {
        // given
        Product product = saveProduct(100);
        List<Order> orders = saveOrders(product, 6);
        fakePaymentClient.willTimeout();
        for (Order order : orders) {
            catchThrowable(() -> approve(order));
        }
        Order rejected = orders.get(5);
        assertThat(orderStatus(rejected)).isEqualTo(OrderStatus.PENDING);

        // when
        fakePaymentClient.willApprove();
        Thread.sleep(OPEN_WAIT.toMillis() + 100);
        PaymentResponse response = approve(rejected);

        // then
        assertThat(response.orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(orderStatus(rejected)).isEqualTo(OrderStatus.PAID);
        assertThat(stock(product)).as("결과 모름 5건 + 결제 1건").isEqualTo(100 - 6 * 2);
        Payment payment = paymentRepository.findByOrderId(rejected.getId()).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payment.getApprovedAmount()).isEqualTo(rejected.getTotalPrice());
        assertThat(payment.getFailureCode()).isNull();
        assertThat(payment.getIdempotencyKey()).isEqualTo("key-" + rejected.getId());
        assertThat(paymentRepository.findAll().stream().filter(p -> p.getOrderId().equals(rejected.getId())))
                .as("서킷 거절 때 Payment를 만들지 않았으므로 재요청 뒤 1건").hasSize(1);
    }

    /** 주문마다 다른 클라이언트 멱등키와 paymentKey로 결제한다. 같은 주문은 같은 키다. */
    private PaymentResponse approve(Order order) {
        return approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.CARD);
    }

    private static ErrorCode errorCode(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).getErrorCode();
    }

    private Product saveProduct(int stock) {
        return productRepository.save(Product.create("키보드", PRICE, stock));
    }

    private List<Order> saveOrders(Product product, int count) {
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            orders.add(orderRepository.save(Order.create(100L, List.of(new OrderLine(product, 2)))));
        }
        return orders;
    }

    private int stock(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStock();
    }

    private OrderStatus orderStatus(Order order) {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }

    private long countOrders(OrderStatus status) {
        return orderRepository.findAll().stream().filter(o -> o.getStatus() == status).count();
    }
}
