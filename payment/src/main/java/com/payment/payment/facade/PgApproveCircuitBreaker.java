package com.payment.payment.facade;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.core.IntervalFunction;
import lombok.extern.slf4j.Slf4j;

/**
 * 토스 승인 호출용 서킷 브레이커. 토스 장애 동안 새 승인을 토스에 보내지 않고 바로 거절해서,
 * 우리 주문 {@code PAYMENT_UNKNOWN}과 묶인 재고가 쌓이지 않게 한다. (phase-05 5-5)
 * <p>
 * 토스 호출을 감싸지 않고 허가와 결과 알림을 나눠 쓴다. {@link PaymentFacade}가 순서를 지킨다.
 * <pre>
 * tryAcquirePermission()  결제 시작 트랜잭션 앞. false면 DB를 건드리지 않고 거절 → 우리 주문 PENDING 그대로
 * releasePermission()     토스를 부르지 않고 끝났을 때 (재전송 응답, PG 호출 전 거절, 결제 시작 예외)
 * recordResponded()       토스가 응답함: 승인, 거절, 키 오류 → 성공으로 센다
 * recordNoResponse()      토스가 응답하지 않음: 재시도까지 결과 모름, 연결 실패 → 실패로 센다
 * </pre>
 * 허가를 받았으면 반드시 셋 중 하나로 끝낸다. 그러지 않으면 반열기의 시험 허가가 결과 없이 사라져 반열기에 갇힌다.
 * <p>
 * 상태는 서버 인스턴스마다 따로 가진다(메모리).
 */
@Slf4j
public final class PgApproveCircuitBreaker {

    private static final String NAME = "pgApprove";

    private final CircuitBreaker circuitBreaker;

    private PgApproveCircuitBreaker(CircuitBreaker circuitBreaker) {
        this.circuitBreaker = circuitBreaker;
        circuitBreaker.getEventPublisher().onStateTransition(event ->
                log.warn("승인 서킷 상태 변경: {}", event.getStateTransition()));
    }

    /**
     * @param openWaitInitial    처음 열렸을 때 유지 시간
     * @param openWaitMultiplier 반열기 시험이 실패해 다시 열릴 때마다 곱하는 값 (닫히면 처음 값으로 돌아간다)
     * @param openWaitMax        열림 유지 시간의 최댓값
     */
    public static PgApproveCircuitBreaker of(int slidingWindowSize, int minimumNumberOfCalls, float failureRateThreshold,
                                             int permittedCallsInHalfOpen, Duration openWaitInitial,
                                             double openWaitMultiplier, Duration openWaitMax) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(slidingWindowSize)
                .minimumNumberOfCalls(minimumNumberOfCalls)
                .failureRateThreshold(failureRateThreshold)
                .permittedNumberOfCallsInHalfOpenState(permittedCallsInHalfOpen)
                .waitIntervalFunctionInOpenState(
                        IntervalFunction.ofExponentialBackoff(openWaitInitial, openWaitMultiplier, openWaitMax))
                // 열림 시간이 지난 뒤 첫 요청이 올 때 반열기로 넘어간다. 따로 타이머 스레드를 두지 않는다.
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build();
        return new PgApproveCircuitBreaker(CircuitBreaker.of(NAME, config));
    }

    /** 항상 허가하고 아무것도 세지 않는다. 서킷과 상관없는 테스트에서 쓴다. */
    public static PgApproveCircuitBreaker disabled() {
        CircuitBreaker circuitBreaker = CircuitBreaker.ofDefaults(NAME);
        circuitBreaker.transitionToDisabledState();
        return new PgApproveCircuitBreaker(circuitBreaker);
    }

    public boolean tryAcquirePermission() {
        return circuitBreaker.tryAcquirePermission();
    }

    public void releasePermission() {
        circuitBreaker.releasePermission();
    }

    public void recordResponded(long elapsedNanos) {
        circuitBreaker.onSuccess(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordNoResponse(long elapsedNanos, Throwable cause) {
        circuitBreaker.onError(elapsedNanos, TimeUnit.NANOSECONDS, cause);
    }

    public CircuitBreaker.State state() {
        return circuitBreaker.getState();
    }
}
