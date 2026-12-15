package com.payment.payment.infrastructure;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 슬랙 웹훅 설정. (phase-06 6-1) 웹훅 URL은 시크릿이라 코드·git에 두지 않고 환경변수 {@code SLACK_WEBHOOK_URL}로만 넣는다.
 * URL이 없으면 이 설정은 켜지지 않고 {@link LogPaymentNotifier}가 받는다.
 */
@Validated
@ConfigurationProperties(prefix = "app.notification.slack")
public record SlackNotificationProperties(
        @NotBlank String webhookUrl,
        @NotNull @DefaultValue("2s") Duration connectTimeout,
        @NotNull @DefaultValue("5s") Duration readTimeout) {

    /** 웹훅 URL 자체가 비밀 값이라 로그에 찍히지 않게 가린다. */
    @Override
    public String toString() {
        return "SlackNotificationProperties[webhookUrl=****, connectTimeout=" + connectTimeout
                + ", readTimeout=" + readTimeout + "]";
    }
}
