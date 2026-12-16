package com.payment.payment.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.order.domain.StockShortage;
import com.payment.order.domain.StockShortageException;
import com.payment.order.domain.StockShortageReason;
import com.payment.order.dto.CreateOrderRequest;
import com.payment.order.service.OrderService;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentDeclinedException;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PgPaymentStatus;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.payment.service.PaymentCancelStateService;
import com.payment.payment.service.PessimisticLockPaymentStateService;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.product.domain.ProductStatus;
import com.payment.support.IntegrationTestSupport;
import com.payment.payment.domain.PaymentMethod;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * phase-05 5-3: 상품 2개 주문의 승인·실패·취소·대사에서 재고가 <b>항목마다</b> 맞게 차감·복구되는지 실제 MySQL과 가짜 PG로 확인한다.
 * <p>
 * 조건: 상품 A(10,000원, 재고 5) × 2 + 상품 B(3,000원, 재고 4) × 1 → 서버 금액 23,000원.
 * 결제 시작 후 재고는 A 3, B 3. 두 상품의 수량을 다르게 둬서 "항목 수량만큼"을 상품마다 구분해 본다.
 * 테스트 메서드에 @Transactional을 붙이지 않는다. 선점·반영 트랜잭션이 각각 실제로 커밋돼야 하기 때문이다.
 */
class MultiItemOrderPaymentTest extends IntegrationTestSupport {

    private static final long PRICE_A = 10_000L;
    private static final long PRICE_B = 3_000L;
    private static final int STOCK_A = 5;
    private static final int STOCK_B = 4;
    private static final int QUANTITY_A = 2;
    private static final int QUANTITY_B = 1;
    private static final long SERVER_AMOUNT = PRICE_A * QUANTITY_A + PRICE_B * QUANTITY_B;

    /** 대사 기준 5분을 넘긴 시간 */
    private static final int AGED_MINUTES = 6;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private OrderService orderService;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService approveStateService;

    @Autowired
    private PaymentCancelStateService cancelStateService;

    @Autowired
    private PaymentReconciliationFacade reconciliationFacade;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private PaymentFacade approveFacade;
    private PaymentCancelFacade cancelFacade;

    private Product productA;
    private Product productB;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
        approveFacade = new PaymentFacade(approveStateService, fakePaymentClient);
        cancelFacade = new PaymentCancelFacade(cancelStateService, fakePaymentClient);
        productA = productRepository.save(Product.create("키보드", PRICE_A, STOCK_A));
        productB = productRepository.save(Product.create("마우스", PRICE_B, STOCK_B));
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.execute("DELETE FROM payment_cancel");
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    // ---- 승인 ----

    @Test
    @DisplayName("M1 — A(재고 5)×2 + B(재고 4)×1, 정상 승인 → 주문 PAID, 결제 금액 23,000원, 재고 A 3·B 3으로 항목 수량만큼 차감, PG 승인 1번")
    void approveDeductsEachItem() {
        // given
        Order order = saveOrder();

        // when
        PaymentResponse response = approve(order);

        // then
        assertThat(response.orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(response.amount()).isEqualTo(SERVER_AMOUNT);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(stock(productA)).isEqualTo(STOCK_A - QUANTITY_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B - QUANTITY_B);
        assertThat(fakePaymentClient.approveCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("M2 — A×2 + B×1, PG 거절 → 주문·결제 FAILED(PAYMENT_DECLINED), 선차감한 재고는 A 5·B 4로 두 상품 모두 복구")
    void declineRestoresEachItem() {
        // given
        Order order = saveOrder();
        fakePaymentClient.willDecline("한도 초과");

        // when
        Throwable thrown = catchThrowable(() -> approve(order));

        // then
        assertThat(thrown).isInstanceOf(PaymentDeclinedException.class);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment(order).getFailureCode()).isEqualTo(ErrorCode.PAYMENT_DECLINED.name());
        assertThat(stock(productA)).isEqualTo(STOCK_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B);
    }

    @Test
    @DisplayName("M3 — 주문 생성 뒤 B 재고가 0이 됨(A 충분·B 부족), 결제 시작 → PG 호출 없이 주문·결제 FAILED(STOCK_NOT_AVAILABLE), A 재고 5 그대로(일부 차감 없음), B 재고 0 그대로")
    void oneItemShortFailsWholeOrderWithoutPartialDeduction() {
        // given
        Order order = saveOrder();
        setStock(productB, 0);

        // when // then
        assertThatThrownBy(() -> approve(order))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE));
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment(order).getFailureCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE.name());
        assertThat(stock(productA)).as("A만 차감하고 거절하면 재고가 샌다. 전부 검사 후 전부 차감이어야 한다").isEqualTo(STOCK_A);
        assertThat(stock(productB)).isZero();
        assertThat(fakePaymentClient.approveCallCount()).isZero();
    }

    @Test
    @DisplayName("M3-1 — A(재고 5)×2 + B(재고 1로 줄임)×1, 정상 승인 → B만 재고 0이 되어 상품 SOLD_OUT, A는 재고 3으로 상품 ON_SALE 그대로")
    void onlyDepletedProductBecomesSoldOut() {
        // given
        Order order = saveOrder();
        setStock(productB, 1);

        // when
        PaymentResponse response = approve(order);

        // then
        assertThat(response.orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(stock(productA)).isEqualTo(STOCK_A - QUANTITY_A);
        assertThat(productStatus(productA)).as("재고가 남은 A는 판매중 그대로").isEqualTo(ProductStatus.ON_SALE);
        assertThat(stock(productB)).isZero();
        assertThat(productStatus(productB)).as("재고가 0이 된 B만 품절").isEqualTo(ProductStatus.SOLD_OUT);
    }

    // ---- 취소 ----

    @Test
    @DisplayName("M4 — A×2 + B×1 PAID(재고 A 3·B 3), 취소 성공 → 주문·결제 CANCELED, 재고 A 5·B 4로 복구, 항목 2개 모두 cancel_status CANCELED")
    void cancelRestoresEachItemAndCancelsAllItems() {
        // given
        Order order = saveOrder();
        approve(order);
        assertThat(itemCancelStatuses(order)).as("준비 확인: 취소 전 항목은 NOT_CANCELED")
                .containsOnly("NOT_CANCELED");

        // when
        PaymentResponse canceled = cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심");

        // then
        assertThat(canceled.orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(stock(productA)).isEqualTo(STOCK_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B);
        assertThat(itemCancelStatusesByProduct(order)).containsExactlyInAnyOrder(
                tuple(productA.getId(), "CANCELED"),
                tuple(productB.getId(), "CANCELED"));
    }

    @Test
    @DisplayName("M4-1 — A×2 + B×1 우리 주문 CANCELED(재고 A 5·B 4로 복구됨)에 새 키로 다시 취소 → ORDER_ALREADY_CANCELED(409), PG 취소 호출 없음, 취소 시도 기록 추가 없음, 재고는 한 번만 복구돼 A 5·B 4 그대로")
    void cancelAgainWithNewKeyIsRejectedAndRestoresOnce() {
        // given
        Order order = saveOrder();
        approve(order);
        cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심");
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.CANCELED);
        int cancelCallsBefore = fakePaymentClient.cancelCallCount();

        // when
        Throwable thrown = catchThrowable(
                () -> cancelFacade.cancel(order.getId(), "cancel-key-new-" + order.getId(), "단순 변심"));

        // then
        assertThat(thrown).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ORDER_ALREADY_CANCELED));
        assertThat(fakePaymentClient.cancelCallCount()).as("다시 PG 취소를 부르지 않는다").isEqualTo(cancelCallsBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_cancel WHERE order_id = ?", Long.class, order.getId()))
                .as("주문 상태가 바뀌지 않는 거절은 시도가 아니므로 기록하지 않는다").isEqualTo(1L);
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(stock(productA)).as("두 번 복구되면 7이 된다").isEqualTo(STOCK_A);
        assertThat(stock(productB)).as("두 번 복구되면 5가 된다").isEqualTo(STOCK_B);
        assertThat(itemCancelStatuses(order)).hasSize(2).containsOnly("CANCELED");
    }

    // ---- 승인 대사 ----

    @Test
    @DisplayName("M5 — A×2 + B×1 승인 타임아웃 PAYMENT_UNKNOWN 6분 경과, PG 조회 DONE 23,000원 → 주문 PAID, 재고 A 3·B 3 유지(선차감이므로 건드리지 않음)")
    void paymentReconcileDoneKeepsDeduction() {
        // given
        Order order = paymentUnknownOrder();
        fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

        // when
        reconciliationFacade.reconcilePayments();

        // then
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(stock(productA)).isEqualTo(STOCK_A - QUANTITY_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B - QUANTITY_B);
    }

    @Test
    @DisplayName("M6 — A×2 + B×1 승인 타임아웃 PAYMENT_UNKNOWN 6분 경과, PG 조회 ABORTED → 주문·결제 FAILED, 재고 A 5·B 4로 두 상품 모두 복구")
    void paymentReconcileAbortedRestoresEachItem() {
        // given
        Order order = paymentUnknownOrder();
        fakePaymentClient.willLookup(PgPaymentStatus.ABORTED, SERVER_AMOUNT);

        // when
        reconciliationFacade.reconcilePayments();

        // then
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(stock(productA)).isEqualTo(STOCK_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B);
        assertThat(itemCancelStatuses(order)).as("FAILED는 취소가 아니므로 항목은 NOT_CANCELED 그대로")
                .containsOnly("NOT_CANCELED");
    }

    // ---- 취소 대사 ----

    @Test
    @DisplayName("M7 — A×2 + B×1 PAID 후 취소 타임아웃 CANCEL_UNKNOWN 6분 경과, PG 조회 CANCELED → 주문·결제 CANCELED, 재고 A 5·B 4로 복구, 항목 2개 모두 CANCELED")
    void cancelReconcileCanceledRestoresEachItem() {
        // given
        Order order = cancelUnknownOrder();
        fakePaymentClient.willLookup(PgPaymentStatus.CANCELED, SERVER_AMOUNT);

        // when
        reconciliationFacade.reconcileCancels();

        // then
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.CANCELED);
        assertThat(payment(order).getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(stock(productA)).isEqualTo(STOCK_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B);
        assertThat(itemCancelStatuses(order)).hasSize(2).containsOnly("CANCELED");
    }

    @Test
    @DisplayName("M8 — A×2 + B×1 CANCEL_UNKNOWN 6분 경과, PG 조회 DONE(취소 안 됨) → 주문 PAID, 재고 A 3·B 3 그대로, 항목 2개 모두 NOT_CANCELED")
    void cancelReconcileNotCanceledKeepsDeduction() {
        // given
        Order order = cancelUnknownOrder();
        fakePaymentClient.willLookup(PgPaymentStatus.DONE, SERVER_AMOUNT);

        // when
        reconciliationFacade.reconcileCancels();

        // then
        assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
        assertThat(stock(productA)).isEqualTo(STOCK_A - QUANTITY_A);
        assertThat(stock(productB)).isEqualTo(STOCK_B - QUANTITY_B);
        assertThat(itemCancelStatuses(order)).hasSize(2).containsOnly("NOT_CANCELED");
    }

    // ---- 주문 생성 ----

    @Test
    @DisplayName("M9 — 실제 DB에서 A(재고 5)×1 + B(재고 4)×5 + C(판매중지)×1 주문 생성 → 거절, 주문할 수 없는 B(OUT_OF_STOCK)·C(NOT_ON_SALE)가 요청 순서대로 함께 담기고 주문·항목은 저장되지 않음")
    void createRejectsWithAllUnavailableProducts() {
        // given
        Product productC = productRepository.save(Product.create("모니터", 200_000L, 3));
        productC.changeStatus(ProductStatus.STOPPED);
        productRepository.save(productC);
        CreateOrderRequest request = new CreateOrderRequest(100L, List.of(
                new CreateOrderRequest.Item(productA.getId(), 1),
                new CreateOrderRequest.Item(productB.getId(), 5),
                new CreateOrderRequest.Item(productC.getId(), 1)));

        // when
        Throwable thrown = catchThrowable(() -> orderService.create(request));

        // then
        assertThat(thrown).isInstanceOfSatisfying(StockShortageException.class, e -> assertThat(e.getShortages())
                .containsExactly(
                        new StockShortage(productB.getId(), 5, STOCK_B, StockShortageReason.OUT_OF_STOCK),
                        new StockShortage(productC.getId(), 1, 3, StockShortageReason.NOT_ON_SALE)));
        assertThat(orderRepository.count()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM order_item", Long.class)).isZero();
    }

    // ---- 대상 상태 만들기 (실제 흐름으로 만든 뒤 시간만 옮긴다) ----

    /** 승인 타임아웃 → PAYMENT_UNKNOWN / UNKNOWN, 재고 A 3·B 3 */
    private Order paymentUnknownOrder() {
        Order order = saveOrder();
        fakePaymentClient.willTimeout();
        catchThrowable(() -> approve(order));
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
        age(order);
        fakePaymentClient.reset();
        return order;
    }

    /** 승인 → 취소 타임아웃 → CANCEL_UNKNOWN / 결제 APPROVED, 재고 A 3·B 3 */
    private Order cancelUnknownOrder() {
        Order order = saveOrder();
        approve(order);
        fakePaymentClient.willTimeoutCancel();
        catchThrowable(() -> cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심"));
        assertThat(orderStatus(order)).as("준비 확인").isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        age(order);
        fakePaymentClient.reset();
        return order;
    }

    private Order saveOrder() {
        return orderRepository.save(Order.create(100L, List.of(
                new OrderLine(productA, QUANTITY_A),
                new OrderLine(productB, QUANTITY_B))));
    }

    private PaymentResponse approve(Order order) {
        return approveFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.CARD);
    }

    /** 시각은 JVM 기준으로 넣는다. (엔티티의 @UpdateTimestamp와 같은 시계) */
    private void age(Order order) {
        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusMinutes(AGED_MINUTES), order.getId());
    }

    private void setStock(Product product, int stock) {
        Product found = productRepository.findById(product.getId()).orElseThrow();
        found.update(found.getName(), found.getPrice(), stock);
        productRepository.save(found);
    }

    private ProductStatus productStatus(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStatus();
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

    private List<String> itemCancelStatuses(Order order) {
        return jdbcTemplate.queryForList(
                "SELECT cancel_status FROM order_item WHERE order_id = ?", String.class, order.getId());
    }

    private List<org.assertj.core.groups.Tuple> itemCancelStatusesByProduct(Order order) {
        return jdbcTemplate.query("SELECT product_id, cancel_status FROM order_item WHERE order_id = ?",
                (rs, rowNum) -> tuple(rs.getLong("product_id"), rs.getString("cancel_status")), order.getId());
    }
}
