package com.payment.common.kafka;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * 소비자 재시도 설정. (phase-06 6-2, decisions.md "슬랙 소비자 실패 처리") <b>운영 근거 없는 초기값이다.</b>
 * 실패한 메시지에서 멈추고 {@code initialInterval}부터 두 배씩 {@code maxInterval}까지 늘리며 끝없이 다시 시도한다.
 * 횟수로 DLT에 보내지 않는다(슬랙 전체 장애 동안의 알림이 전부 DLT로 쓸려 가지 않게).
 *
 * @param initialInterval    첫 실패 뒤 기다리는 시간
 * @param maxInterval        간격 상한
 * @param errorLogFromAttempt 같은 메시지가 이 횟수째 실패한 때부터 {@code log.error} (그 전은 {@code log.warn})
 */
@Validated
@ConfigurationProperties(prefix = "app.kafka.consumer-retry")
public record KafkaConsumerRetryProperties(
        @NotNull @DefaultValue("1m") Duration initialInterval,
        @NotNull @DefaultValue("30m") Duration maxInterval,
        @Positive @DefaultValue("10") int errorLogFromAttempt) {
}
