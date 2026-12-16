package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.payment.common.kafka.KafkaTopics;
import com.payment.common.kafka.UnprocessableMessageException;
import com.payment.delivery.domain.Delivery;
import com.payment.delivery.domain.DeliveryRepository;
import com.payment.delivery.domain.DeliveryStatus;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderLine;
import com.payment.order.domain.OrderRepository;
import com.payment.payment.domain.OutboxEventType;
import com.payment.payment.domain.Payment;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentEventPublisher;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentNotifier;
import com.payment.payment.domain.PaymentOutboxRepository;
import com.payment.payment.domain.PaymentRepository;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.facade.PaymentOutboxRelay;
import com.payment.payment.infrastructure.FakePaymentClient;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

/**
 * 결제 완료 → Outbox → Kafka {@code payment-completed} → 슬랙·배송 두 소비자 그룹 (phase-06 6-2 완료 조건).
 * 실제 MySQL·Kafka 컨테이너 위에서 돈다. 슬랙 출구({@link PaymentNotifier})만 목으로 바꾼다.
 * <ul>
 *   <li>이 클래스만 리스너를 켠다. 다른 테스트 클래스의 컨텍스트는 꺼 두어 같은 그룹에 소비자가 겹치지 않는다.</li>
 *   <li>재시도 간격은 1분 → 200ms로 줄이고, error 로그는 3번째 실패부터로 줄였다.</li>
 *   <li>토픽은 클래스 안에서 이어 쓰므로, 테스트마다 서로 다른 주문 id로 보고 끝날 때 슬랙 그룹이 막혀 있지 않게 돌려 둔다.</li>
 * </ul>
 */
@TestPropertySource(properties = {
        "spring.kafka.listener.auto-startup=true",
        "app.kafka.consumer-retry.initial-interval=200ms",
        "app.kafka.consumer-retry.max-interval=400ms",
        "app.kafka.consumer-retry.error-log-from-attempt=3"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // 끝나면 소비자를 내려 다른 클래스의 데이터를 건드리지 않게
class PaymentCompletedKafkaTest extends IntegrationTestSupport {

    private static final long PRICE = 10_000L;
    private static final Duration WAIT = Duration.ofSeconds(30);
    /** 실행마다 다른 주문 id 대역. 컨테이너를 재사용해도 앞 실행의 메시지와 섞이지 않게. 실제 주문 행은 없다(소비자는 우리 주문을 읽지 않는다) */
    private static final long ORDER_ID_BASE = 9_000_000_000L + (System.currentTimeMillis() % 1_000_000) * 1_000;
    private static final AtomicInteger ORDER_SEQ = new AtomicInteger(1);

    @MockitoBean
    private PaymentNotifier slackNotifier;

    @Autowired private PaymentEventPublisher eventPublisher;
    @Autowired private PaymentOutboxRelay relay;
    @Autowired private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired private DeliveryRepository deliveryRepository;
    @Autowired private PaymentOutboxRepository outboxRepository;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private ProductRepository productRepository;
    @Autowired private FakePaymentClient fakePaymentClient;
    @Autowired private PessimisticLockPaymentStateService pessimisticStateService;
    @Autowired private JdbcTemplate jdbcTemplate;

    /** 슬랙 목이 받은 사건(성공·실패 모두), 받은 순서대로. 소비자 스레드가 쓴다. */
    private final List<PaymentCompletedEvent> slackCalls = new CopyOnWriteArrayList<>();
    /** 슬랙 목이 성공으로 끝낸 사건. */
    private final List<PaymentCompletedEvent> slackDelivered = new CopyOnWriteArrayList<>();
    /** 주문 id → 슬랙 목이 던질 예외. 없으면 성공. */
    private volatile Function<PaymentCompletedEvent, RuntimeException> slackFailure = e -> null;

    @BeforeEach
    void setUp() {
        outboxRepository.deleteAllInBatch();
        fakePaymentClient.reset();
        doAnswer(invocation -> {
            PaymentCompletedEvent event = invocation.getArgument(0);
            slackCalls.add(event);
            RuntimeException failure = slackFailure.apply(event);
            if (failure != null) {
                throw failure;
            }
            slackDelivered.add(event);
            return null;
        }).when(slackNotifier).notifyPaid(any());
    }

    @AfterEach
    void cleanUp() {
        slackFailure = e -> null; // 막힌 메시지가 있으면 풀어 다음 테스트로 넘기지 않는다
        outboxRepository.deleteAllInBatch();
        deliveryRepository.deleteAllInBatch();
        jdbcTemplate.execute("DELETE FROM payment_virtual_account");
        paymentRepository.deleteAllInBatch();
        jdbcTemplate.update("DELETE FROM order_item");
        orderRepository.deleteAllInBatch();
        productRepository.deleteAllInBatch();
        fakePaymentClient.reset();
    }

    @Test
    @DisplayName("K1 — 카드 승인(상품 1 × 재고 5, 수량 2) 뒤 워커가 한 번 돌면 Outbox 행에 published_at이 찍히고, Kafka를 거쳐 슬랙 그룹은 그 결제(20,000원)를 1번 알리고 배송 그룹은 그 주문의 배송을 READY로 1건 만든다")
    void paymentCompletedReachesBothGroups() {
        // given
        Product product = productRepository.save(Product.create("키보드", PRICE, 5));
        Order order = orderRepository.save(Order.create(100L, List.of(new OrderLine(product, 2))));
        new PaymentFacade(pessimisticStateService, fakePaymentClient)
                .approve(order.getId(), "key-" + order.getId(), order.getTotalPrice(), "payment-key-" + order.getId(), PaymentMethod.CARD);
        Payment payment = paymentRepository.findByOrderId(order.getId()).orElseThrow();
        PaymentCompletedEvent expected = new PaymentCompletedEvent(order.getId(), payment.getId(), payment.getPaymentKey(), 20_000L);

        // when
        int published = relay.relay();

        // then
        assertThat(published).isEqualTo(1);
        assertThat(outboxRepository.findByOrderIdAndEventType(order.getId(), OutboxEventType.PAYMENT_COMPLETED)
                .orElseThrow().getPublishedAt()).isNotNull();
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(slackDelivered).containsExactly(expected);
            assertThat(deliveriesOf(order.getId())).singleElement()
                    .extracting(Delivery::getStatus).isEqualTo(DeliveryStatus.READY);
        });
    }

    @Test
    @DisplayName("K2 — 같은 결제 완료가 Kafka에 두 번 들어가면(워커가 보낸 직후 기록 전에 죽어 재발행) 배송 행은 1개다. 슬랙은 두 번 알린다(허용한 중복)")
    void duplicateMessageCreatesOneDelivery() {
        // given
        PaymentCompletedEvent event = event(nextOrderId());

        // when
        eventPublisher.publishPaid(event);
        eventPublisher.publishPaid(event);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(slackDelivered).containsExactly(event, event));
        await().atMost(WAIT).untilAsserted(() -> assertThat(deliveriesOf(event.orderId())).hasSize(1));
        // 두 번째 메시지까지 처리한 뒤에도 1개 그대로인지 한 번 더 본다(배송 그룹이 두 번째를 늦게 처리했을 수 있다)
        await().pollDelay(Duration.ofSeconds(1)).atMost(WAIT)
                .untilAsserted(() -> assertThat(deliveriesOf(event.orderId())).hasSize(1));
    }

    @Test
    @DisplayName("K3 — 슬랙이 503을 계속 주면 슬랙 그룹은 첫 메시지(A)에서 멈춰 다시 시도하고 B를 알리지 않는다. 그동안 배송 그룹은 A·B 배송을 모두 만든다. 슬랙이 돌아오면 A, B 순서로 1번씩 알린다")
    void blockedSlackGroupDoesNotBlockDelivery() {
        // given
        PaymentCompletedEvent a = event(nextOrderId());
        PaymentCompletedEvent b = event(nextOrderId());
        slackFailure = e -> HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "503", null, null, null);

        // when
        eventPublisher.publishPaid(a);
        eventPublisher.publishPaid(b);

        // then: 배송은 진행, 슬랙은 A에서 멈춤(A를 여러 번 시도, B는 시도조차 안 함)
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(deliveriesOf(a.orderId())).hasSize(1);
            assertThat(deliveriesOf(b.orderId())).hasSize(1);
        });
        await().atMost(WAIT).untilAsserted(() -> assertThat(callsFor(a)).isGreaterThanOrEqualTo(3));
        assertThat(callsFor(b)).isZero();
        assertThat(slackDelivered).isEmpty();

        // when: 슬랙이 돌아옴
        slackFailure = e -> null;

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(slackDelivered).containsExactly(a, b));
        assertThat(dltKeys()).doesNotContain(String.valueOf(a.orderId()), String.valueOf(b.orderId()));
    }

    @Test
    @DisplayName("K4 — 슬랙이 A만 4xx로 거절하면 A는 1번만 시도하고 DLT로 옮겨지며, 슬랙 그룹은 멈추지 않고 B를 알린다. 배송은 A·B 모두 만든다")
    void clientErrorGoesToDltWithoutBlocking() {
        // given
        PaymentCompletedEvent a = event(nextOrderId());
        PaymentCompletedEvent b = event(nextOrderId());
        slackFailure = e -> e.orderId().equals(a.orderId())
                ? new UnprocessableMessageException("슬랙이 알림을 거절했다(400)", null)
                : null;

        // when
        eventPublisher.publishPaid(a);
        eventPublisher.publishPaid(b);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(slackDelivered).containsExactly(b));
        assertThat(callsFor(a)).isEqualTo(1);
        await().atMost(WAIT).untilAsserted(() -> assertThat(dltKeys()).contains(String.valueOf(a.orderId())));
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(deliveriesOf(a.orderId())).hasSize(1);
            assertThat(deliveriesOf(b.orderId())).hasSize(1);
        });
    }

    @Test
    @DisplayName("K5 — 슬랙이 A에 429(한도 초과)를 한 번 주면 DLT로 보내지 않고 같은 메시지를 다시 시도해 알린다. A 시도 2번, 알림 1번, 그 뒤 B")
    void tooManyRequestsIsRetried() {
        // given
        PaymentCompletedEvent a = event(nextOrderId());
        PaymentCompletedEvent b = event(nextOrderId());
        AtomicInteger aFailures = new AtomicInteger();
        slackFailure = e -> e.orderId().equals(a.orderId()) && aFailures.getAndIncrement() == 0
                ? HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "429", null, null, null)
                : null;

        // when
        eventPublisher.publishPaid(a);
        eventPublisher.publishPaid(b);

        // then
        await().atMost(WAIT).untilAsserted(() -> assertThat(slackDelivered).containsExactly(a, b));
        assertThat(callsFor(a)).isEqualTo(2);
        assertThat(dltKeys()).doesNotContain(String.valueOf(a.orderId()));
    }

    @Test
    @DisplayName("K6 — 읽을 수 없는 payload(JSON 아님)가 들어오면 두 그룹 모두 다시 시도하지 않고 DLT로 옮긴 뒤, 다음 정상 메시지를 슬랙은 알리고 배송은 만든다")
    void unreadablePayloadGoesToDlt() throws Exception {
        // given
        String poisonKey = "poison-" + UUID.randomUUID();
        PaymentCompletedEvent next = event(nextOrderId());

        // when
        kafkaTemplate.send(KafkaTopics.PAYMENT_COMPLETED, poisonKey, "not-json").get();
        eventPublisher.publishPaid(next);

        // then
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(slackDelivered).containsExactly(next);
            assertThat(deliveriesOf(next.orderId())).hasSize(1);
        });
        // 두 그룹이 각자 DLT로 옮긴다
        await().atMost(WAIT).untilAsserted(() -> assertThat(dltKeys()).filteredOn(poisonKey::equals).hasSize(2));
        assertThat(slackCalls).doesNotContainNull();
    }

    @Test
    @DisplayName("K7 — 최후의 보루: 같은 주문의 배송 행을 앞단 조회 없이 하나 더 넣으면 UNIQUE(order_id)가 막는다")
    void uniqueOrderIdIsLastResort() {
        // given
        long orderId = nextOrderId();
        deliveryRepository.saveAndFlush(Delivery.ready(orderId));

        // when // then
        assertThatThrownBy(() -> deliveryRepository.saveAndFlush(Delivery.ready(orderId)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(deliveriesOf(orderId)).hasSize(1);
    }

    private static long nextOrderId() {
        return ORDER_ID_BASE + ORDER_SEQ.getAndIncrement();
    }

    private static PaymentCompletedEvent event(long orderId) {
        return new PaymentCompletedEvent(orderId, orderId, "payment-key-" + orderId, PRICE);
    }

    private long callsFor(PaymentCompletedEvent event) {
        return slackCalls.stream().filter(event::equals).count();
    }

    private List<Delivery> deliveriesOf(long orderId) {
        return deliveryRepository.findAll().stream().filter(d -> d.getOrderId().equals(orderId)).toList();
    }

    /** DLT에 쌓인 메시지 키 전부. 매번 새 그룹으로 처음부터 읽는다. */
    private static List<String> dltKeys() {
        Properties props = new Properties();
        props.putAll(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-dlt-reader-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()));
        List<String> keys = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(KafkaTopics.PAYMENT_COMPLETED_DLT));
            long deadline = System.currentTimeMillis() + 3_000;
            while (System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(300))) {
                    keys.add(record.key());
                }
            }
        }
        return keys;
    }
}
