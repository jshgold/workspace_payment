package com.payment.payment.infrastructure;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 승인 쪽 서킷 브레이커 기준값. 운영 근거가 없는 초기값이다. (phase-05 5-5, decisions "승인 서킷 기준값")
 *
 * @param slidingWindowSize        최근 몇 건의 승인 호출로 판단하는가 (재시도 포함 고객 요청 1건 = 1건)
 * @param minimumNumberOfCalls     이만큼 모이기 전에는 열지 않는다
 * @param failureRateThreshold     실패(결과 모름·연결 실패) 비율(%)이 이 이상이면 연다
 * @param permittedCallsInHalfOpen 반열기에서 토스로 보내 볼 시험 요청 수
 * @param openWaitInitial          처음 열렸을 때 유지 시간
 * @param openWaitMultiplier       반열기 시험이 실패해 다시 열릴 때마다 곱하는 값
 * @param openWaitMax              열림 유지 시간의 최댓값
 */
@Validated
@ConfigurationProperties(prefix = "app.pg.circuit-breaker")
public record PgCircuitBreakerProperties(
        @Min(1) int slidingWindowSize,
        @Min(1) int minimumNumberOfCalls,
        @Min(1) @Max(100) float failureRateThreshold,
        @Min(1) int permittedCallsInHalfOpen,
        @NotNull Duration openWaitInitial,
        @DecimalMin("1.0") double openWaitMultiplier,
        @NotNull Duration openWaitMax) {
}
