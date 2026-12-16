package com.payment.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.payment.common.kafka.KafkaTopics;
import com.payment.delivery.domain.DeliveryRepository;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentEventPublisher;
import com.payment.payment.domain.PaymentNotifier;
import com.payment.support.IntegrationTestSupport;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.MemberDescription;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpServerErrorException;

/**
 * 재시도 간격이 {@code max.poll.interval.ms}보다 길어도 소비자가 그룹에서 쫓겨나지 않는지 본다. (phase-06 6-2)
 * 운영 값은 간격 최대 30분, {@code max.poll.interval.ms} 5분이다. 스레드를 재우는 방식이면 5분이 지나 쫓겨나고 리밸런스가 돈다.
 * 컨테이너를 잠시 세우는 방식({@code ContainerPausingBackOffHandler})은 세운 동안에도 poll이 돌아 그룹에 남는다.
 * 여기서는 비율만 같게 줄였다: {@code max.poll.interval.ms} 1초, 간격 3초.
 */
@TestPropertySource(properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.properties.max.poll.interval.ms=1000",
        "app.kafka.consumer-retry.initial-interval=3s",
        "app.kafka.consumer-retry.max-interval=3s"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentCompletedKafkaLongBackoffTest extends IntegrationTestSupport {

    private static final long ORDER_ID = 8_000_000_000L + System.currentTimeMillis() % 1_000_000;

    @MockitoBean
    private PaymentNotifier slackNotifier;

    @Autowired private PaymentEventPublisher eventPublisher;
    @Autowired private DeliveryRepository deliveryRepository;
    @Autowired private KafkaListenerEndpointRegistry registry;

    @AfterEach
    void cleanUp() {
        deliveryRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("L1 — 슬랙이 503을 두 번 주고(간격 3초 > max.poll.interval 1초) 세 번째에 성공하면, 슬랙 그룹은 그동안 쫓겨나지 않고(member id 그대로) 같은 메시지를 3번째에 알린다")
    void longBackOffKeepsGroupMembership() throws Exception {
        // given
        PaymentCompletedEvent event = new PaymentCompletedEvent(ORDER_ID, ORDER_ID, "payment-key-" + ORDER_ID, 10_000L);
        AtomicInteger attempts = new AtomicInteger();
        List<Long> attemptTimes = new CopyOnWriteArrayList<>();
        List<PaymentCompletedEvent> delivered = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            PaymentCompletedEvent received = invocation.getArgument(0);
            if (!received.equals(event)) {
                return null; // 앞선 실행이 남긴 메시지는 그냥 통과시킨다
            }
            attemptTimes.add(System.currentTimeMillis());
            if (attempts.incrementAndGet() <= 2) {
                throw HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "503", null, null, null);
            }
            delivered.add(received);
            return null;
        }).when(slackNotifier).notifyPaid(any());
        await().atMost(Duration.ofSeconds(30)).until(() ->
                !registry.getListenerContainer("paymentCompletedSlack").getAssignedPartitions().isEmpty());

        Set<String> membersBefore = slackGroupMemberIds();

        // when
        eventPublisher.publishPaid(event);

        // then
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(delivered).containsExactly(event));
        assertThat(attempts.get()).isEqualTo(3);
        // 재시도 사이가 실제로 max.poll.interval(1초)보다 길었다
        assertThat(attemptTimes.get(1) - attemptTimes.get(0)).isGreaterThanOrEqualTo(2_500);
        assertThat(attemptTimes.get(2) - attemptTimes.get(1)).isGreaterThanOrEqualTo(2_500);
        // 쫓겨났다 다시 들어오면 브로커가 새 member id를 준다. 끝에 파티션이 할당돼 있는지만 보면 재가입을 놓친다(처음 L1이 그랬다)
        assertThat(slackGroupMemberIds()).isEqualTo(membersBefore);
    }

    private static Set<String> slackGroupMemberIds() throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            return admin.describeConsumerGroups(List.of(KafkaTopics.SLACK_NOTIFIER_GROUP)).all().get()
                    .get(KafkaTopics.SLACK_NOTIFIER_GROUP).members().stream()
                    .map(MemberDescription::consumerId)
                    .collect(Collectors.toSet());
        }
    }
}
