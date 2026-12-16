package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.facade.PaymentCancelFacade;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;
import com.payment.payment.domain.PaymentMethod;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * phase-05 5-3: 여러 상품 행을 잠글 때의 데드락.
 * <ul>
 *   <li>D1: 잠금 순서를 고정하지 않으면(A→B / B→A) MySQL이 데드락을 감지하고 한쪽을 롤백한다(에러 1213). 본 구현 코드는 쓰지 않는다.</li>
 *   <li>D2: 본 구현(상품 id 오름차순 잠금)으로는 [A,B]·[B,A] 주문이 동시에 몰려도 데드락이 없고 재고가 음수가 되지 않는다.</li>
 *   <li>D4: 복구(취소)도 같은 순서로 잠그므로 [A,B]·[B,A] 우리 주문 PAID를 동시에 취소해도 데드락이 없고 재고가 전부 돌아온다.</li>
 * </ul>
 * 동시성 테스트이므로 @Transactional을 붙이지 않고 데이터는 @AfterEach에서 지운다.
 */
@Tag("concurrency")
class MultiItemLockOrderTest extends IntegrationTestSupport {

    private static final Logger log = LoggerFactory.getLogger(MultiItemLockOrderTest.class);

    private static final long PRICE = 10_000L;
    private static final int MYSQL_DEADLOCK_ERROR = 1213;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private FakePaymentClient fakePaymentClient;

    @Autowired
    private PessimisticLockPaymentStateService stateService;

    @Autowired
    private PaymentCancelStateService cancelStateService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private PaymentFacade paymentFacade;
    private PaymentCancelFacade cancelFacade;

    @BeforeEach
    void setUp() {
        fakePaymentClient.reset();
        paymentFacade = new PaymentFacade(stateService, fakePaymentClient);
        cancelFacade = new PaymentCancelFacade(cancelStateService, fakePaymentClient);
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

    @Test
    @DisplayName("D1 — 데드락 재현: 트랜잭션 1이 상품 A→B, 트랜잭션 2가 B→A 순서로 FOR UPDATE 하면 MySQL이 데드락을 감지해 한쪽만 롤백(에러 1213)하고, 다른 쪽은 두 행을 모두 잠근 뒤 커밋한다")
    void reversedLockOrderDeadlocks() throws Exception {
        // given: 상품 A, B. 두 트랜잭션이 각자 첫 행을 잠근 뒤에야 두 번째 행을 요청하도록 맞춘다
        Long a = productRepository.save(Product.create("키보드", PRICE, 5)).getId();
        Long b = productRepository.save(Product.create("마우스", PRICE, 5)).getId();
        CountDownLatch firstLocked1 = new CountDownLatch(1);
        CountDownLatch firstLocked2 = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            // when
            Future<Throwable> tx1 = executor.submit(() -> lockInOrder(a, b, firstLocked1, firstLocked2));
            Future<Throwable> tx2 = executor.submit(() -> lockInOrder(b, a, firstLocked2, firstLocked1));
            Throwable result1 = tx1.get(30, TimeUnit.SECONDS);
            Throwable result2 = tx2.get(30, TimeUnit.SECONDS);

            // then
            List<Throwable> failures = new ArrayList<>();
            if (result1 != null) failures.add(result1);
            if (result2 != null) failures.add(result2);
            log.info("[D1] tx1(A→B) = {}, tx2(B→A) = {}", describe(result1), describe(result2));

            assertThat(failures).as("한쪽만 데드락 희생자로 롤백되고, 다른 쪽은 성공한다").hasSize(1);
            assertThat(mysqlErrorCode(failures.get(0))).as("MySQL ER_LOCK_DEADLOCK").isEqualTo(MYSQL_DEADLOCK_ERROR);
        } finally {
            firstLocked1.countDown();
            firstLocked2.countDown();
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("D2 — 상품 A·B 재고 각 5, [A,B] 순서로 담은 주문 10건과 [B,A] 순서로 담은 주문 10건(각 수량 1)을 동시에 결제 → 데드락 없이 5건 성공, 15건 STOCK_NOT_AVAILABLE, A·B 모두 성공 건수 + 최종 재고 = 5, 재고 음수 없음")
    void mixedItemOrderHasNoDeadlock() throws InterruptedException {
        // given
        int initialStock = 5;
        int ordersPerDirection = 10;
        Product a = productRepository.save(Product.create("키보드", PRICE, initialStock));
        Product b = productRepository.save(Product.create("마우스", PRICE, initialStock));
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < ordersPerDirection; i++) {
            orders.add(saveOrder(a, b));
            orders.add(saveOrder(b, a));
        }

        // when
        long startedAt = System.currentTimeMillis();
        List<Throwable> failures = approveConcurrently(orders);
        long elapsedMs = System.currentTimeMillis() - startedAt;

        // then
        int total = orders.size();
        long succeeded = total - failures.size();
        long stockShortages = failures.stream()
                .filter(e -> e instanceof BusinessException be && be.getErrorCode() == ErrorCode.STOCK_NOT_AVAILABLE)
                .count();
        long deadlocks = failures.stream().filter(e -> mysqlErrorCode(e) == MYSQL_DEADLOCK_ERROR).count();
        log.info("[D2] 재고 A {} · B {} / 주문 {}건([A,B] {} + [B,A] {}) 동시 결제 → 성공 {}, 재고 부족 {}, 데드락 {}, 기타 실패 {}, 최종 재고 A {} · B {}, 소요 {}ms",
                initialStock, initialStock, total, ordersPerDirection, ordersPerDirection,
                succeeded, stockShortages, deadlocks, failures.size() - stockShortages,
                stock(a), stock(b), elapsedMs);
        failures.stream()
                .filter(e -> !(e instanceof BusinessException be && be.getErrorCode() == ErrorCode.STOCK_NOT_AVAILABLE))
                .forEach(e -> log.warn("[D2] 재고 부족 외 실패", e));

        assertThat(deadlocks).isZero();
        assertThat(stockShortages).as("실패는 모두 재고 부족이어야 한다").isEqualTo(failures.size());
        assertThat(succeeded).isEqualTo(initialStock);
        assertThat(succeeded + stock(a)).isEqualTo(initialStock);
        assertThat(succeeded + stock(b)).isEqualTo(initialStock);
        assertThat(stock(a)).isGreaterThanOrEqualTo(0);
        assertThat(stock(b)).isGreaterThanOrEqualTo(0);
        long paid = orders.stream().filter(o -> orderStatus(o) == OrderStatus.PAID).count();
        assertThat(paid).isEqualTo(succeeded);
    }

    @Test
    @DisplayName("D4 — 상품 A·B 재고 각 30, [A,B] 순서로 담은 우리 주문 PAID 10건과 [B,A] 순서로 담은 PAID 10건(각 수량 1, 결제 후 재고 각 10)을 동시에 취소 → 데드락(1213) 없이 20건 모두 성공, 우리 주문 20건 모두 CANCELED, 재고 A·B 모두 초기값 30으로 전부 복구")
    void mixedItemOrderCancelHasNoDeadlock() throws InterruptedException {
        // given: 순서대로 결제해 PAID 20건을 만든다 (재고 30 → 10)
        int initialStock = 30;
        int ordersPerDirection = 10;
        Product a = productRepository.save(Product.create("키보드", PRICE, initialStock));
        Product b = productRepository.save(Product.create("마우스", PRICE, initialStock));
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < ordersPerDirection; i++) {
            orders.add(saveOrder(a, b));
            orders.add(saveOrder(b, a));
        }
        for (Order order : orders) {
            paymentFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                    "payment-key-" + order.getId(), PaymentMethod.CARD);
        }
        assertThat(orders).as("준비 확인: 모두 우리 주문 PAID")
                .allMatch(o -> orderStatus(o) == OrderStatus.PAID);
        assertThat(stock(a)).as("준비 확인").isEqualTo(initialStock - orders.size());
        assertThat(stock(b)).as("준비 확인").isEqualTo(initialStock - orders.size());

        // when
        long startedAt = System.currentTimeMillis();
        List<Throwable> failures = cancelConcurrently(orders);
        long elapsedMs = System.currentTimeMillis() - startedAt;

        // then
        long deadlocks = failures.stream().filter(e -> mysqlErrorCode(e) == MYSQL_DEADLOCK_ERROR).count();
        long canceled = orders.stream().filter(o -> orderStatus(o) == OrderStatus.CANCELED).count();
        log.info("[D4] 재고 A {} · B {} / PAID 주문 {}건([A,B] {} + [B,A] {}) 동시 취소 → 성공 {}, 데드락 {}, 기타 실패 {}, 최종 재고 A {} · B {}, CANCELED {}건, 소요 {}ms",
                initialStock, initialStock, orders.size(), ordersPerDirection, ordersPerDirection,
                orders.size() - failures.size(), deadlocks, failures.size() - deadlocks,
                stock(a), stock(b), canceled, elapsedMs);
        failures.forEach(e -> log.warn("[D4] 실패", e));

        assertThat(deadlocks).isZero();
        assertThat(failures).isEmpty();
        assertThat(canceled).isEqualTo(orders.size());
        assertThat(stock(a)).as("취소 성공 건수만큼 전부 복구").isEqualTo(initialStock);
        assertThat(stock(b)).as("취소 성공 건수만큼 전부 복구").isEqualTo(initialStock);
    }

    // ---- D3: 잠금 순서 고정 전·후 비교 (재고를 넉넉히 둬서 모든 주문이 잠금 구간까지 간다) ----

    private static final int CONTENTION_STOCK = 1000;
    private static final int CONTENTION_ORDERS_PER_DIRECTION = 50;

    @Test
    @DisplayName("D3-1 — 고정 전(실험용): 상품 A·B 재고 각 1000, [A,B] 50건 + [B,A] 50건을 항목 순서대로 한 행씩 FOR UPDATE 후 차감 → 데드락(1213)이 난다")
    void itemOrderRowByRowLockingDeadlocks() throws InterruptedException {
        // given
        Product a = productRepository.save(Product.create("키보드", PRICE, CONTENTION_STOCK));
        Product b = productRepository.save(Product.create("마우스", PRICE, CONTENTION_STOCK));

        // when
        ContentionResult result = deductConcurrently(a, b, false);

        // then
        log.info("[D3-1 항목 순서, 한 행씩] {}", result.describe(stock(a), stock(b)));
        assertThat(result.deadlocks()).as("잠금 순서를 고정하지 않으면 데드락이 난다").isPositive();
        assertThat(result.succeeded() + stock(a)).as("데드락 희생자는 롤백되므로 재고는 성공 건수만큼만 줄어든다").isEqualTo(CONTENTION_STOCK);
        assertThat(result.succeeded() + stock(b)).isEqualTo(CONTENTION_STOCK);
    }

    @Test
    @DisplayName("D3-2 — 고정 후(실험용): D3-1과 같은 조건에서 잠그는 순서만 상품 id 오름차순으로 바꿈 → 데드락 0, 100건 모두 성공, 재고 A·B 각 900")
    void sortedRowByRowLockingHasNoDeadlock() throws InterruptedException {
        // given
        Product a = productRepository.save(Product.create("키보드", PRICE, CONTENTION_STOCK));
        Product b = productRepository.save(Product.create("마우스", PRICE, CONTENTION_STOCK));

        // when
        ContentionResult result = deductConcurrently(a, b, true);

        // then
        log.info("[D3-2 id 오름차순, 한 행씩] {}", result.describe(stock(a), stock(b)));
        assertThat(result.deadlocks()).isZero();
        assertThat(result.failures()).isEmpty();
        assertThat(stock(a)).isEqualTo(CONTENTION_STOCK - 2 * CONTENTION_ORDERS_PER_DIRECTION);
        assertThat(stock(b)).isEqualTo(CONTENTION_STOCK - 2 * CONTENTION_ORDERS_PER_DIRECTION);
    }

    @Test
    @DisplayName("D3-3 — 본 구현: D3-1과 같은 조건([A,B] 50건 + [B,A] 50건, 재고 각 1000)을 PaymentFacade로 동시에 결제 → 데드락 0, 100건 모두 PAID, 재고 A·B 각 900")
    void realImplementationUnderContentionHasNoDeadlock() throws InterruptedException {
        // given
        Product a = productRepository.save(Product.create("키보드", PRICE, CONTENTION_STOCK));
        Product b = productRepository.save(Product.create("마우스", PRICE, CONTENTION_STOCK));
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < CONTENTION_ORDERS_PER_DIRECTION; i++) {
            orders.add(saveOrder(a, b));
            orders.add(saveOrder(b, a));
        }

        // when
        long startedAt = System.currentTimeMillis();
        List<Throwable> failures = approveConcurrently(orders);
        long elapsedMs = System.currentTimeMillis() - startedAt;

        // then
        long deadlocks = failures.stream().filter(e -> mysqlErrorCode(e) == MYSQL_DEADLOCK_ERROR).count();
        log.info("[D3-3 본 구현] 주문 {}건 → 성공 {}, 데드락 {}, 기타 실패 {}, 최종 재고 A {} · B {}, 소요 {}ms",
                orders.size(), orders.size() - failures.size(), deadlocks, failures.size() - deadlocks,
                stock(a), stock(b), elapsedMs);
        failures.forEach(e -> log.warn("[D3-3] 실패", e));

        assertThat(deadlocks).isZero();
        assertThat(failures).isEmpty();
        assertThat(stock(a)).isEqualTo(CONTENTION_STOCK - orders.size());
        assertThat(stock(b)).isEqualTo(CONTENTION_STOCK - orders.size());
    }

    /**
     * 주문 하나 = 트랜잭션 하나로, 상품 두 개를 한 행씩 FOR UPDATE 한 뒤 각각 1개 차감한다. 본 구현이 아니라 실험용 SQL이다.
     * 절반은 [A,B], 절반은 [B,A] 순서로 담긴 주문이다. {@code sorted}가 false면 담긴 순서대로, true면 id 오름차순으로 잠근다.
     */
    private ContentionResult deductConcurrently(Product a, Product b, boolean sorted) throws InterruptedException {
        int total = CONTENTION_ORDERS_PER_DIRECTION * 2;
        ExecutorService executor = Executors.newFixedThreadPool(total);
        CountDownLatch ready = new CountDownLatch(total);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(total);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        for (int i = 0; i < total; i++) {
            List<Long> itemOrder = i % 2 == 0 ? List.of(a.getId(), b.getId()) : List.of(b.getId(), a.getId());
            List<Long> lockOrder = sorted ? itemOrder.stream().sorted().toList() : itemOrder;
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    tx.executeWithoutResult(status -> {
                        for (Long productId : lockOrder) {
                            jdbcTemplate.queryForObject("SELECT stock FROM product WHERE id = ? FOR UPDATE",
                                    Integer.class, productId);
                        }
                        for (Long productId : lockOrder) {
                            jdbcTemplate.update("UPDATE product SET stock = stock - 1 WHERE id = ?", productId);
                        }
                    });
                } catch (Throwable e) {
                    failures.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        long startedAt = System.currentTimeMillis();
        ready.await();
        start.countDown();
        done.await();
        long elapsedMs = System.currentTimeMillis() - startedAt;
        executor.shutdown();
        return new ContentionResult(total, List.copyOf(failures), elapsedMs);
    }

    private record ContentionResult(int total, List<Throwable> failures, long elapsedMs) {

        long succeeded() {
            return total - failures.size();
        }

        long deadlocks() {
            return failures.stream().filter(e -> mysqlErrorCode(e) == MYSQL_DEADLOCK_ERROR).count();
        }

        String describe(int stockA, int stockB) {
            return "주문 %d건 → 성공 %d, 데드락 %d, 기타 실패 %d, 최종 재고 A %d · B %d, 소요 %dms".formatted(
                    total, succeeded(), deadlocks(), failures.size() - deadlocks(), stockA, stockB, elapsedMs);
        }
    }

    /**
     * 한 트랜잭션에서 first → second 순서로 상품 행을 FOR UPDATE 한다. 본 구현이 아니라 실험용 SQL이다.
     *
     * @return 성공하면 null, 실패하면 예외
     */
    private Throwable lockInOrder(Long first, Long second, CountDownLatch myFirstLocked, CountDownLatch otherFirstLocked) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try {
            tx.executeWithoutResult(status -> {
                jdbcTemplate.queryForObject("SELECT id FROM product WHERE id = ? FOR UPDATE", Long.class, first);
                myFirstLocked.countDown();
                awaitQuietly(otherFirstLocked);
                jdbcTemplate.queryForObject("SELECT id FROM product WHERE id = ? FOR UPDATE", Long.class, second);
            });
            return null;
        } catch (Throwable e) {
            return e;
        }
    }

    private List<Throwable> approveConcurrently(List<Order> orders) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(orders.size());
        CountDownLatch ready = new CountDownLatch(orders.size());
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(orders.size());
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();

        for (Order order : orders) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    paymentFacade.approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                            "payment-key-" + order.getId(), PaymentMethod.CARD);
                } catch (Throwable e) {
                    failures.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        done.await();
        executor.shutdown();
        return List.copyOf(failures);
    }

    private List<Throwable> cancelConcurrently(List<Order> orders) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(orders.size());
        CountDownLatch ready = new CountDownLatch(orders.size());
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(orders.size());
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();

        for (Order order : orders) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    cancelFacade.cancel(order.getId(), "cancel-key-" + order.getId(), "단순 변심");
                } catch (Throwable e) {
                    failures.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        boolean finished = done.await(60, TimeUnit.SECONDS);
        executor.shutdown();
        assertThat(finished).as("모든 취소가 60초 안에 끝나야 한다(멈춤 없음)").isTrue();
        return List.copyOf(failures);
    }

    /** 원인 사슬에서 SQLException을 찾아 MySQL 에러 코드를 돌려준다. 없으면 -1 */
    private static int mysqlErrorCode(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getErrorCode();
            }
        }
        return -1;
    }

    private static String describe(Throwable e) {
        return e == null ? "성공" : e.getClass().getSimpleName() + "(MySQL " + mysqlErrorCode(e) + ")";
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Order saveOrder(Product first, Product second) {
        return orderRepository.save(Order.create(100L, List.of(new OrderLine(first, 1), new OrderLine(second, 1))));
    }

    private int stock(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStock();
    }

    private OrderStatus orderStatus(Order order) {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }
}
