package com.payment.payment.domain;

import java.time.Duration;

/**
 * 슬랙 실패 재시도 간격과 멈춤 기준. (decisions.md "슬랙 실패 재시도와 멈춤")
 * n번째 실패 뒤 간격은 {@code min(initialBackoff × 2^(n-1), maxBackoff)}이고, {@code maxAttempts}번째 실패면 멈춘다.
 * 기본값(1분, 30분, 10회)이면 멈추기까지 1+2+4+8+16+30×4 = 151분.
 */
public record OutboxRetryPolicy(Duration initialBackoff, Duration maxBackoff, int maxAttempts) {

    public OutboxRetryPolicy {
        if (initialBackoff == null || initialBackoff.isNegative() || initialBackoff.isZero()) {
            throw new IllegalArgumentException("initialBackoff는 0보다 커야 한다: " + initialBackoff);
        }
        if (maxBackoff == null || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("maxBackoff는 initialBackoff 이상이어야 한다: " + maxBackoff);
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts는 0보다 커야 한다: " + maxAttempts);
        }
    }

    /** @param failedAttempts 이번 실패까지 센 실패 횟수 (1부터) */
    public Duration backoffAfter(int failedAttempts) {
        int shift = Math.min(Math.max(failedAttempts - 1, 0), 30); // 2^30배면 어떤 상한도 넘는다. 넘침 방지
        Duration doubled = initialBackoff.multipliedBy(1L << shift);
        return doubled.compareTo(maxBackoff) > 0 ? maxBackoff : doubled;
    }

    public boolean shouldStop(int failedAttempts) {
        return failedAttempts >= maxAttempts;
    }
}
