package com.payment.payment.service;

import java.time.Duration;

import com.payment.payment.domain.OutboxRetryPolicy;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * 결제 완료 Outbox 워커 설정. (phase-06 6-1) <b>운영 근거 없는 초기값이다.</b>
 *
 * @param interval       회차 사이 간격 (앞 회차가 끝난 뒤부터). 고객 알림의 대역이라 짧게
 * @param batchSize      한 회차에 보내는 최대 행 수
 * @param initialBackoff 첫 실패 뒤 기다리는 시간. 실패할 때마다 두 배
 * @param maxBackoff     실패 간격 상한
 * @param maxAttempts    이만큼 실패하면 {@code failed_at}을 찍고 멈춘다
 */
@Validated
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxProperties(
        @NotNull @DefaultValue("5s") Duration interval,
        @Positive @DefaultValue("100") int batchSize,
        @NotNull @DefaultValue("1m") Duration initialBackoff,
        @NotNull @DefaultValue("30m") Duration maxBackoff,
        @Positive @DefaultValue("10") int maxAttempts) {

    public OutboxRetryPolicy retryPolicy() {
        return new OutboxRetryPolicy(initialBackoff, maxBackoff, maxAttempts);
    }
}
