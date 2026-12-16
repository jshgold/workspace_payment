package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.OutboxEventType;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentNotifier;
import com.payment.payment.domain.PaymentOutbox;
import com.payment.payment.domain.PaymentOutboxRepository;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.domain.PgPaymentLookup;
import com.payment.payment.domain.PgPaymentStatus;
import com.payment.payment.domain.PgVirtualAccount;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.facade.PaymentOutboxRelay;
import com.payment.payment.facade.PaymentReconciliationFacade;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpServerErrorException;

import tools.jackson.databind.json.JsonMapper;

/**
 * 결제 완료 Outbox(phase-06 6-1)를 실제 MySQL로 검증한다. 알림 출구(PaymentNotifier = 슬랙)만 목으로 바꾼다.
 * <ul>
 *   <li>기록: 우리 주문을 PAID로 바꾸는 세 경로가 같은 트랜잭션에서 행을 남기고, 롤백·거절이면 남기지 않는다.</li>
 *   <li>전달: 워커(스케줄러는 테스트에서 꺼져 있어 직접 부른다)가 보내고, 보낸 행은 다시 보내지 않는다. 실패는 백오프·멈춤.</li>
 * </ul>
 * 테스트 메서드에 @Transactional을 붙이지 않는다. 결제 완료가 실제로 커밋돼야 하기 때문이다.
 */
class PaymentCompletedOutboxTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;

    @MockitoBean
    private PaymentNotifier paymentNotifier;

    @MockitoSpyBean
    private PaymentOutboxService outboxService;

    @Autowired
    private PaymentOutboxRelay relay;

    @Autowired
    private PaymentOutboxRepository outboxRepository;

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
    private PaymentReconciliationFacade reconciliationFacade;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void setUp() {
        // 다른 테스트 클래스가 결제를 완료하며 남긴 행이 워커 대상에 섞이지 않게 비우고 시작한다.
        outboxRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @AfterEach
    void cleanUp() {
        outboxRepository.deleteAllInBatch();
        jdbcTemplate.execute("DELETE FROM payment_virtual_account");
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @Nested
    @DisplayName("기록: 결제 완료와 같은 트랜잭션")
    class Record {

        @Test
        @DisplayName("O1 — 카드 승인(상품 1 × 재고 5, 수량 2)이 커밋되면 Outbox 행 1개(PAYMENT_COMPLETED, 안 보냄, 실패 0회, 바로 보낼 수 있음)가 생기고 payload는 그 결제다. 알림은 아직 나가지 않는다")
        void cardApprovalRecordsOutbox() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 2);

            // when
            PaymentResponse response = approve(order);

            // then
            PaymentOutbox outbox = outboxOf(order);
            assertThat(outbox.getEventType()).isEqualTo(OutboxEventType.PAYMENT_COMPLETED);
            assertThat(outbox.getPublishedAt()).isNull();
            assertThat(outbox.getFailedAt()).isNull();
            assertThat(outbox.getAttemptCount()).isZero();
            assertThat(outbox.getNextAttemptAt()).isBeforeOrEqualTo(LocalDateTime.now());
            assertThat(payloadOf(outbox)).isEqualTo(new PaymentCompletedEvent(
                    order.getId(), response.paymentId(), response.paymentKey(), 2 * PRICE));
            verify(paymentNotifier, never()).notifyPaid(any());
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(stock(product)).isEqualTo(3);
        }

        @Test
        @DisplayName("O2 — complete 트랜잭션이 Outbox INSERT 뒤 롤백되면 Outbox 행도 없고, 우리 주문 PAYING·Payment REQUESTED 그대로다")
        void rollbackLeavesNoOutbox() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 3);
            pessimisticStateService.startPaying(command(order));

            // when
            transactionTemplate.executeWithoutResult(status -> {
                pessimisticStateService.complete(order.getId(),
                        PgApproveResult.done("payment-key-" + order.getId(), 3 * PRICE, PaymentMethod.CARD));
                status.setRollbackOnly();
            });

            // then
            assertThat(outboxRepository.findAll()).isEmpty();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAYING);
            assertThat(stock(product)).isEqualTo(2);
            Payment payment = paymentOf(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REQUESTED);
            assertThat(payment.getApprovedAmount()).isNull();
        }

        @Test
        @DisplayName("O3 — 결제 시작에서 재고 부족(재고 5 중 4가 빠져 1, 수량 3)으로 거절되면 PG를 부르지 않고 Outbox 행도 없다. 재고 1 그대로, 우리 Payment FAILED(STOCK_NOT_AVAILABLE)")
        void stockShortageLeavesNoOutbox() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 3);
            drainStock(product, 4);

            // when // then
            assertThatThrownBy(() -> approve(order))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE));
            assertThat(outboxRepository.findAll()).isEmpty();
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.FAILED);
            assertThat(fakePaymentClient.approveCallCount()).isZero();
            assertThat(stock(product)).as("차감하지 않았으므로 남은 1 그대로").isEqualTo(1);
            Payment payment = paymentOf(order);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE.name());
        }

        @Test
        @DisplayName("O4 — 이미 PAID인 주문에 complete가 두 번 와도 Outbox 행은 1개이고 우리 주문 PAID, 행은 안 보냄·실패 0회·payload 그대로다")
        void duplicateCompleteRecordsOnce() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 1);
            pessimisticStateService.startPaying(command(order));
            PgApproveResult result = PgApproveResult.done("payment-key-" + order.getId(), PRICE, PaymentMethod.CARD);

            // when
            pessimisticStateService.complete(order.getId(), result);
            pessimisticStateService.complete(order.getId(), result);

            // then
            assertThat(outboxRepository.findAll()).hasSize(1);
            assertThat(stock(product)).isEqualTo(4);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            PaymentOutbox outbox = outboxOf(order);
            assertThat(outbox.getPublishedAt()).isNull();
            assertThat(outbox.getFailedAt()).isNull();
            assertThat(outbox.getAttemptCount()).isZero();
            Payment payment = paymentOf(order);
            assertThat(payloadOf(outbox)).as("두 번째 complete가 payload를 바꾸지 않는다").isEqualTo(new PaymentCompletedEvent(
                    order.getId(), payment.getId(), payment.getPaymentKey(), PRICE));
        }

        @Test
        @DisplayName("O5 — 승인 타임아웃으로 PAYMENT_UNKNOWN인 주문(수량 2)을 6분 뒤 승인 대사가 PG 조회 DONE 20,000원으로 PAID 확정하면 Outbox 행 1개, payload 금액 20,000(주문 id·Payment id·paymentKey 일치), 안 보냄·실패 0회")
        void paymentReconciliationRecordsOutbox() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 2);
            fakePaymentClient.willTimeout();
            catchThrowable(() -> approve(order));
            assertThat(outboxRepository.findAll()).as("결과 모름에서는 기록하지 않는다").isEmpty();
            jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?",
                    LocalDateTime.now().minusMinutes(6), order.getId());
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(PgPaymentStatus.DONE, 2 * PRICE);

            // when
            reconciliationFacade.reconcilePayments();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payloadOf(outboxOf(order)).amount()).isEqualTo(2 * PRICE);
            assertInitialOutboxOnly(order, 2 * PRICE);
        }

        @Test
        @DisplayName("O6 — 가상계좌(수량 2) 발급만으로는 Outbox 행이 없고, 입금 확정 대기(5분)를 지난 입금 대사 DONE 20,000원으로 PAID가 되면 행 1개(payload 주문 id·Payment id·paymentKey·20,000 일치, 안 보냄·실패 0회)")
        void depositConfirmationRecordsOutbox() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 2);
            fakePaymentClient.willIssueVirtualAccount(new PgVirtualAccount("20", "X6000000000000",
                    LocalDateTime.now().plusHours(23).withNano(0), "secret-" + order.getId()));
            approve(order, PaymentMethod.VIRTUAL_ACCOUNT);
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(outboxRepository.findAll()).as("입금 대기는 결제 완료가 아니다").isEmpty();
            jdbcTemplate.update("UPDATE payment_virtual_account SET deposit_seen_at = ? WHERE payment_id = ?",
                    LocalDateTime.now().minusMinutes(6), paymentRepository.findByOrderId(order.getId()).orElseThrow().getId());
            fakePaymentClient.reset();
            fakePaymentClient.willLookup(new PgPaymentLookup(PgPaymentStatus.DONE, 2 * PRICE, PaymentMethod.VIRTUAL_ACCOUNT, null));

            // when
            reconciliationFacade.reconcileDeposits();

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(payloadOf(outboxOf(order)).amount()).isEqualTo(2 * PRICE);
            assertInitialOutboxOnly(order, 2 * PRICE);
        }

        @Test
        @DisplayName("O7 — 같은 주문·같은 사건으로 Outbox 행을 하나 더 넣으면 UNIQUE(order_id, event_type)가 막는다")
        void uniqueOrderEvent() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 1);
            approve(order);

            // when // then
            assertThatThrownBy(() -> outboxRepository.saveAndFlush(
                    PaymentOutbox.paymentCompleted(order.getId(), "{}", LocalDateTime.now())))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(outboxRepository.findAll()).hasSize(1);
        }

        @Test
        @DisplayName("O8 — 여러 상품 주문(10,000원 × 2 + 5,000원 × 3)을 카드 승인하면 Outbox 행 1개, payload 금액은 전체 합계 35,000이다")
        void multiItemOrderPayloadIsTotal() {
            // given
            Product keyboard = productRepository.save(Product.create("키보드", 10_000L, 5));
            Product mouse = productRepository.save(Product.create("마우스", 5_000L, 5));
            Order order = orderRepository.save(Order.create(100L,
                    List.of(new OrderLine(keyboard, 2), new OrderLine(mouse, 3))));

            // when
            PaymentResponse response = approve(order);

            // then
            assertThat(orderStatus(order)).isEqualTo(OrderStatus.PAID);
            assertThat(outboxRepository.findAll()).hasSize(1);
            assertThat(payloadOf(outboxOf(order))).isEqualTo(new PaymentCompletedEvent(
                    order.getId(), response.paymentId(), response.paymentKey(), 35_000L));
            assertThat(stock(keyboard)).isEqualTo(3);
            assertThat(stock(mouse)).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("전달: 워커")
    class Relay {

        @Test
        @DisplayName("R1 — 결제 완료 커밋 뒤 워커가 돌기 전에 서버가 죽어도 행이 DB에 남아, 다시 뜬 워커가 1번 보내고 published_at을 찍는다. 다음 회차는 보내지 않는다")
        void survivesRestartAndSendsOnce() {
            // given: 결제 완료까지 커밋됐고, 워커는 아직 돌지 않았다(서버가 여기서 죽었다고 본다)
            Product product = saveProduct(5);
            Order order = saveOrder(product, 2);
            PaymentResponse response = approve(order);
            verify(paymentNotifier, never()).notifyPaid(any());

            // when: 다시 뜬 서버의 워커 두 회차
            int first = relay.relay();
            int second = relay.relay();

            // then
            assertThat(first).isEqualTo(1);
            assertThat(second).isZero();
            verify(paymentNotifier, times(1)).notifyPaid(new PaymentCompletedEvent(
                    order.getId(), response.paymentId(), response.paymentKey(), 2 * PRICE));
            assertThat(outboxOf(order).getPublishedAt()).isNotNull();
        }

        @Test
        @DisplayName("R2 — 결제 완료 뒤 고객이 취소해 우리 주문이 CANCELED여도 워커는 지금 주문 상태를 읽지 않고 결제 완료 알림을 보낸다")
        void sendsEvenIfCanceledLater() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 1);
            approve(order);
            jdbcTemplate.update("UPDATE orders SET status = 'CANCELED' WHERE id = ?", order.getId());

            // when
            relay.relay();

            // then
            verify(paymentNotifier, times(1)).notifyPaid(any());
            assertThat(outboxOf(order).getPublishedAt()).isNotNull();
            Payment payment = paymentOf(order);
            verify(paymentNotifier).notifyPaid(new PaymentCompletedEvent(
                    order.getId(), payment.getId(), payment.getPaymentKey(), PRICE));
        }

        @Test
        @DisplayName("R3 — 슬랙 503이면 실패 1회, 다음 시도는 1분 뒤로 미뤄져 곧바로 다음 회차는 보내지 않는다. 1분이 지나면 다시 보내 성공한다")
        void failureBacksOffThenSucceeds() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 1);
            approve(order);
            doThrow(HttpServerErrorException.create(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "503", null, null, null))
                    .when(paymentNotifier).notifyPaid(any());

            // when
            LocalDateTime before = LocalDateTime.now();
            relay.relay();

            // then
            PaymentOutbox failed = outboxOf(order);
            assertThat(failed.getAttemptCount()).isEqualTo(1);
            assertThat(failed.getPublishedAt()).isNull();
            assertThat(failed.getFailedAt()).isNull();
            assertThat(Duration.between(before, failed.getNextAttemptAt()))
                    .isBetween(Duration.ofSeconds(59), Duration.ofSeconds(65));

            // when: 곧바로 다음 회차
            assertThat(relay.relay()).isZero();
            verify(paymentNotifier, times(1)).notifyPaid(any());

            // when: 1분이 지나고 슬랙이 돌아옴
            reset(paymentNotifier);
            moveNextAttemptToPast(order);
            int sent = relay.relay();

            // then
            assertThat(sent).isEqualTo(1);
            verify(paymentNotifier, times(1)).notifyPaid(any());
            assertThat(outboxOf(order).getPublishedAt()).isNotNull();
            assertThat(outboxOf(order).getAttemptCount()).as("성공은 실패 횟수를 늘리지 않는다").isEqualTo(1);
        }

        @Test
        @DisplayName("R4 — 9번 실패한 행이 10번째도 실패하면 failed_at을 찍고 멈춘다. 그 뒤 회차는 시각이 지나도 보내지 않는다")
        void stopsAfterMaxAttempts() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 1);
            approve(order);
            jdbcTemplate.update("UPDATE payment_outbox SET attempt_count = 9 WHERE order_id = ?", order.getId());
            doThrow(new IllegalStateException("슬랙 장애")).when(paymentNotifier).notifyPaid(any());

            // when
            relay.relay();

            // then
            PaymentOutbox stopped = outboxOf(order);
            assertThat(stopped.getAttemptCount()).isEqualTo(10);
            assertThat(stopped.getFailedAt()).isNotNull();
            assertThat(stopped.getPublishedAt()).isNull();

            // when: 시각이 지나도
            moveNextAttemptToPast(order);
            assertThat(relay.relay()).isZero();
            verify(paymentNotifier, times(1)).notifyPaid(any());
        }

        @Test
        @DisplayName("R5 — 슬랙으로 보낸 직후 published_at 기록이 실패하면 다음 회차에 한 번 더 보낸다(허용한 중복). 그 회차에 기록되면 더는 보내지 않는다")
        void resendsOnceWhenPublishRecordFails() {
            // given
            Product product = saveProduct(5);
            Order order = saveOrder(product, 1);
            approve(order);
            doThrow(new IllegalStateException("DB 연결 끊김")).doCallRealMethod()
                    .when(outboxService).markPublished(anyLong());

            // when
            int first = relay.relay();
            int second = relay.relay();
            int third = relay.relay();

            // then
            assertThat(first).isZero();
            assertThat(second).isEqualTo(1);
            assertThat(third).isZero();
            verify(paymentNotifier, times(2)).notifyPaid(any());
            PaymentOutbox outbox = outboxOf(order);
            assertThat(outbox.getPublishedAt()).isNotNull();
            assertThat(outbox.getAttemptCount()).as("발송은 성공했으므로 실패로 세지 않는다").isZero();
        }

        @Test
        @DisplayName("R6 — 행 셋 중 가운데 주문의 슬랙 발송만 실패해도 나머지 둘은 같은 회차에 보내진다")
        void oneFailureDoesNotBlockOthers() {
            // given
            Product product = saveProduct(10);
            Order first = saveOrder(product, 1);
            Order middle = saveOrder(product, 1);
            Order last = saveOrder(product, 1);
            approve(first);
            approve(middle);
            approve(last);
            doThrow(new IllegalStateException("슬랙 장애")).when(paymentNotifier)
                    .notifyPaid(org.mockito.ArgumentMatchers.argThat(e -> e != null && e.orderId().equals(middle.getId())));

            // when
            int sent = relay.relay();

            // then
            assertThat(sent).isEqualTo(2);
            assertThat(outboxOf(first).getPublishedAt()).isNotNull();
            assertThat(outboxOf(middle).getAttemptCount()).isEqualTo(1);
            assertThat(outboxOf(last).getPublishedAt()).isNotNull();
            assertThat(outboxOf(middle).getPublishedAt()).isNull();
            assertThat(outboxOf(middle).getFailedAt()).isNull();
            verify(paymentNotifier, times(3)).notifyPaid(any());
            verify(paymentNotifier).notifyPaid(argThat(e -> e != null && e.orderId().equals(first.getId())));
            verify(paymentNotifier).notifyPaid(argThat(e -> e != null && e.orderId().equals(middle.getId())));
            verify(paymentNotifier).notifyPaid(argThat(e -> e != null && e.orderId().equals(last.getId())));
        }

        @Test
        @DisplayName("R7 — 보낼 수 있는 행 1개, 백오프로 다음 시도가 10분 뒤인 행, 이미 보낸 행, 멈춘 행이 섞여 있으면 보낼 수 있는 행만 보내고 나머지 셋은 그대로다")
        void relaysOnlySendableRows() {
            // given: 주문 id 9001~9004 (Outbox에는 주문 FK가 없다)
            long sendable = saveRawOutbox(9001L);
            long backingOff = saveRawOutbox(9002L);
            long published = saveRawOutbox(9003L);
            long stopped = saveRawOutbox(9004L);
            LocalDateTime now = LocalDateTime.now();
            jdbcTemplate.update("UPDATE payment_outbox SET attempt_count = 1, next_attempt_at = ? WHERE id = ?",
                    now.plusMinutes(10), backingOff);
            jdbcTemplate.update("UPDATE payment_outbox SET published_at = ?, next_attempt_at = ? WHERE id = ?",
                    now.minusMinutes(1), now.minusMinutes(5), published);
            jdbcTemplate.update("UPDATE payment_outbox SET failed_at = ?, attempt_count = 10, next_attempt_at = ? WHERE id = ?",
                    now.minusMinutes(1), now.minusMinutes(5), stopped);

            // when
            int sent = relay.relay();

            // then
            assertThat(sent).isEqualTo(1);
            verify(paymentNotifier, times(1)).notifyPaid(any());
            verify(paymentNotifier).notifyPaid(argThat(e -> e != null && e.orderId().equals(9001L)));
            assertThat(outboxRepository.findById(sendable).orElseThrow().getPublishedAt()).isNotNull();
            PaymentOutbox waiting = outboxRepository.findById(backingOff).orElseThrow();
            assertThat(waiting.getPublishedAt()).isNull();
            assertThat(waiting.getAttemptCount()).isEqualTo(1);
            assertThat(outboxRepository.findById(published).orElseThrow().getAttemptCount()).isZero();
            PaymentOutbox stoppedRow = outboxRepository.findById(stopped).orElseThrow();
            assertThat(stoppedRow.getPublishedAt()).isNull();
            assertThat(stoppedRow.getAttemptCount()).isEqualTo(10);
        }

        @Test
        @DisplayName("R8 — 회차 건수 상한이 2이고 보낼 행이 3개면 한 회차에 2개만 보내고(next_attempt_at·id 순), 남은 1개는 다음 회차에 보낸다")
        void relayRespectsBatchSize() {
            // given: 회차 건수 상한만 2로 줄인 워커 (나머지 설정은 기본값)
            long firstId = saveRawOutbox(9101L);
            long secondId = saveRawOutbox(9102L);
            long thirdId = saveRawOutbox(9103L);
            LocalDateTime past = LocalDateTime.now().minusMinutes(1);
            jdbcTemplate.update("UPDATE payment_outbox SET next_attempt_at = ? WHERE id IN (?, ?, ?)",
                    past, firstId, secondId, thirdId);
            OutboxProperties smallBatch = new OutboxProperties(
                    Duration.ofSeconds(5), 2, Duration.ofMinutes(1), Duration.ofMinutes(30), 10);
            PaymentOutboxRelay smallRelay = new PaymentOutboxRelay(transactional(
                    new PaymentOutboxService(outboxRepository, smallBatch, jsonMapper)), paymentNotifier);

            // when
            int first = smallRelay.relay();

            // then
            assertThat(first).isEqualTo(2);
            assertThat(outboxRepository.findById(firstId).orElseThrow().getPublishedAt()).isNotNull();
            assertThat(outboxRepository.findById(secondId).orElseThrow().getPublishedAt()).isNotNull();
            assertThat(outboxRepository.findById(thirdId).orElseThrow().getPublishedAt()).isNull();

            // when
            int second = smallRelay.relay();
            int third = smallRelay.relay();

            // then
            assertThat(second).isEqualTo(1);
            assertThat(third).isZero();
            assertThat(outboxRepository.findById(thirdId).orElseThrow().getPublishedAt()).isNotNull();
            verify(paymentNotifier, times(3)).notifyPaid(any());
        }
    }

    private PaymentResponse approve(Order order) {
        return approve(order, PaymentMethod.CARD);
    }

    private PaymentResponse approve(Order order, PaymentMethod method) {
        return new PaymentFacade(pessimisticStateService, fakePaymentClient).approve(order.getId(), "key-" + order.getId(),
                order.getTotalPrice(), "payment-key-" + order.getId(), method);
    }

    private StartPayingCommand command(Order order) {
        return new StartPayingCommand(order.getId(), "key-" + order.getId(), order.getTotalPrice(),
                "payment-key-" + order.getId(), PaymentMethod.CARD);
    }

    private Payment paymentOf(Order order) {
        return paymentRepository.findByOrderId(order.getId()).orElseThrow();
    }

    /** 이 주문의 Outbox 행이 테이블에 1개뿐이고, 초기값(안 보냄·멈추지 않음·실패 0회)이며 payload가 그 결제와 같은지 본다. */
    private void assertInitialOutboxOnly(Order order, long amount) {
        assertThat(outboxRepository.findAll()).hasSize(1);
        PaymentOutbox outbox = outboxOf(order);
        assertThat(outbox.getEventType()).isEqualTo(OutboxEventType.PAYMENT_COMPLETED);
        assertThat(outbox.getPublishedAt()).isNull();
        assertThat(outbox.getFailedAt()).isNull();
        assertThat(outbox.getAttemptCount()).isZero();
        Payment payment = paymentOf(order);
        assertThat(payloadOf(outbox)).isEqualTo(new PaymentCompletedEvent(
                order.getId(), payment.getId(), payment.getPaymentKey(), amount));
    }

    /** 직접 만든 서비스에 빈과 같은 @Transactional 동작을 입힌다. 없으면 markPublished의 변경이 저장되지 않는다. */
    private PaymentOutboxService transactional(PaymentOutboxService target) {
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
        return (PaymentOutboxService) factory.getProxy();
    }

    /** 결제 흐름 없이 Outbox 행만 넣는다. payload는 워커가 읽을 수 있는 실제 결제 완료 JSON이다. */
    private long saveRawOutbox(long orderId) {
        String payload = jsonMapper.writeValueAsString(
                new PaymentCompletedEvent(orderId, orderId, "payment-key-" + orderId, PRICE));
        return outboxRepository.save(PaymentOutbox.paymentCompleted(orderId, payload, LocalDateTime.now())).getId();
    }

    private PaymentOutbox outboxOf(Order order) {
        return outboxRepository.findByOrderIdAndEventType(order.getId(), OutboxEventType.PAYMENT_COMPLETED).orElseThrow();
    }

    private PaymentCompletedEvent payloadOf(PaymentOutbox outbox) {
        return outboxService.readPaymentCompleted(new OutboxMessage(
                outbox.getId(), outbox.getOrderId(), outbox.getPayload()));
    }

    private void moveNextAttemptToPast(Order order) {
        jdbcTemplate.update("UPDATE payment_outbox SET next_attempt_at = ? WHERE order_id = ?",
                LocalDateTime.now().minusSeconds(1), order.getId());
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

    private int stock(Product product) {
        return productRepository.findById(product.getId()).orElseThrow().getStock();
    }

    private void drainStock(Product product, int quantity) {
        Product found = productRepository.findById(product.getId()).orElseThrow();
        found.decreaseStock(quantity);
        productRepository.save(found);
    }
}
