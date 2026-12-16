package com.payment.common.config;

import com.payment.common.kafka.KafkaConsumerRetryProperties;
import com.payment.common.kafka.KafkaTopics;
import com.payment.common.kafka.UnprocessableMessageException;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerPausingBackOffHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerContainerPauseService;
import org.springframework.kafka.listener.ListenerContainerRegistry;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Kafka 토픽과 소비자 실패 처리. (phase-06 6-2, decisions.md "Kafka 구성", "슬랙 소비자 실패 처리")
 * <ul>
 *   <li>토픽 {@code payment-completed}는 파티션 1. 서버 한 대에 그룹마다 소비자 하나라 늘려도 받을 소비자가 없다.</li>
 *   <li>실패 처리는 두 그룹(슬랙, 배송)이 같다. {@link UnprocessableMessageException}만 바로 DLT로 옮기고,
 *       그 밖의 실패는 그 메시지에서 멈춰 1분부터 두 배씩 최대 30분 간격으로 끝없이 다시 시도한다.</li>
 *   <li>멈춘 동안은 컨테이너를 잠시 세운다({@link ContainerPausingBackOffHandler}). 스레드를 30분 재우면
 *       {@code max.poll.interval.ms}(5분)를 넘겨 그룹에서 쫓겨나기 때문이다. 세운 동안에도 poll은 돌아 그룹에 남는다.</li>
 * </ul>
 * Boot는 {@link CommonErrorHandler} 빈 하나를 기본 리스너 컨테이너 팩토리에 붙인다.
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(KafkaConsumerRetryProperties.class)
public class KafkaConfig implements DisposableBean {

    /**
     * 컨테이너를 다시 세울 때 쓰는 스케줄러. 빈으로 등록하지 않는다.
     * {@code TaskScheduler} 빈이 생기면 Boot가 대사·만료·Outbox용 스케줄러(스레드 3)를 만들지 않기 때문이다.
     */
    private final ThreadPoolTaskScheduler pauseScheduler = createPauseScheduler();

    @Bean
    public NewTopic paymentCompletedTopic() {
        return TopicBuilder.name(KafkaTopics.PAYMENT_COMPLETED).partitions(1).replicas(1).build();
    }

    @Bean
    public NewTopic paymentCompletedDltTopic() {
        return TopicBuilder.name(KafkaTopics.PAYMENT_COMPLETED_DLT).partitions(1).replicas(1).build();
    }

    @Bean
    public CommonErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaOperations,
                                                ListenerContainerRegistry registry,
                                                KafkaConsumerRetryProperties properties) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaOperations,
                (record, e) -> new TopicPartition(KafkaTopics.PAYMENT_COMPLETED_DLT, -1));

        ExponentialBackOff backOff = new ExponentialBackOff(properties.initialInterval().toMillis(), 2.0);
        backOff.setMaxInterval(properties.maxInterval().toMillis());
        // 최대 경과 시간·횟수 없음: 끝없이 다시 시도한다. DLT로 가는 것은 아래 UnprocessableMessageException뿐이다.

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff,
                new ContainerPausingBackOffHandler(new ListenerContainerPauseService(registry, pauseScheduler)));
        // 우리 예외 하나를 더한다. 프레임워크 기본 목록(역직렬화·메시지 변환 실패 등, 다시 해도 같은 것)도 그대로 바로 DLT로 간다.
        handler.addNotRetryableExceptions(UnprocessableMessageException.class);
        handler.setRetryListeners(retryLogListener(properties.errorLogFromAttempt()));
        return handler;
    }

    private static RetryListener retryLogListener(int errorLogFromAttempt) {
        return new RetryListener() {
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception ex, int deliveryAttempt) {
                if (deliveryAttempt >= errorLogFromAttempt) {
                    log.error("[Kafka] 같은 메시지가 {}번째 실패했다. 이 그룹은 이 메시지에서 멈춰 있다. topic={}, offset={}, key={}",
                            deliveryAttempt, record.topic(), record.offset(), record.key(), ex);
                } else {
                    log.warn("[Kafka] 메시지 처리 실패 {}번째. 잠시 뒤 다시 시도한다. topic={}, offset={}, key={}",
                            deliveryAttempt, record.topic(), record.offset(), record.key(), ex);
                }
            }

            @Override
            public void recovered(ConsumerRecord<?, ?> record, Exception ex) {
                log.error("[Kafka] 다시 처리해도 같은 결과인 메시지를 DLT({})로 옮기고 다음 메시지로 넘어간다. topic={}, offset={}, key={}",
                        KafkaTopics.PAYMENT_COMPLETED_DLT, record.topic(), record.offset(), record.key(), ex);
            }

            @Override
            public void recoveryFailed(ConsumerRecord<?, ?> record, Exception original, Exception failure) {
                log.error("[Kafka] DLT로 옮기지 못했다. 이 메시지를 다시 시도한다. topic={}, offset={}, key={}",
                        record.topic(), record.offset(), record.key(), failure);
            }
        };
    }

    private static ThreadPoolTaskScheduler createPauseScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("kafka-pause-");
        scheduler.initialize();
        return scheduler;
    }

    @Override
    public void destroy() {
        pauseScheduler.shutdown();
    }
}
