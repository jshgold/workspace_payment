package com.payment.payment.infrastructure;

import com.payment.payment.facade.PgApproveCircuitBreaker;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 승인 쪽 서킷 브레이커 빈. Resilience4j Boot starter 없이 코어로 직접 만든다. (phase-05 5-5) */
@Configuration
@EnableConfigurationProperties(PgCircuitBreakerProperties.class)
public class PgCircuitBreakerConfig {

    @Bean
    public PgApproveCircuitBreaker pgApproveCircuitBreaker(PgCircuitBreakerProperties properties) {
        return PgApproveCircuitBreaker.of(
                properties.slidingWindowSize(),
                properties.minimumNumberOfCalls(),
                properties.failureRateThreshold(),
                properties.permittedCallsInHalfOpen(),
                properties.openWaitInitial(),
                properties.openWaitMultiplier(),
                properties.openWaitMax());
    }
}
