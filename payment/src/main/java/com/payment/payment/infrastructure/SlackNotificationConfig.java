package com.payment.payment.infrastructure;

import java.net.http.HttpClient;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * 웹훅 URL이 있을 때만 슬랙 발송을 켠다. 비어 있으면 {@link LogPaymentNotifier}가 대신 받는다. (decisions.md "웹훅 URL이 없을 때의 알림")
 * 연결·읽기 타임아웃을 두지 않으면 슬랙이 응답하지 않을 때 워커 스레드가 무기한 묶인다.
 */
@Configuration
@ConditionalOnExpression(SlackNotificationConfig.WEBHOOK_URL_PRESENT)
@EnableConfigurationProperties(SlackNotificationProperties.class)
public class SlackNotificationConfig {

    static final String WEBHOOK_URL_PRESENT = "!'${app.notification.slack.webhook-url:}'.isBlank()";

    @Bean
    public SlackPaymentNotifier slackPaymentNotifier(SlackNotificationProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        RestClient restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
        return new SlackPaymentNotifier(restClient, properties.webhookUrl());
    }
}
