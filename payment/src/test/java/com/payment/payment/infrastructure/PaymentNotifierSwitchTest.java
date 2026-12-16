package com.payment.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;

import com.payment.payment.domain.PaymentNotifier;

/**
 * 슬랙 웹훅 URL 유무에 따라 알림 출구가 갈리는지 본다. (phase-06 6-1, decisions.md "웹훅 URL이 없을 때의 알림")
 * URL이 없거나 비어 있으면 {@link LogPaymentNotifier}, 있으면 {@link SlackPaymentNotifier} 하나만 빈으로 남는다.
 */
class PaymentNotifierSwitchTest {

    private static final String WEBHOOK_URL = "app.notification.slack.webhook-url";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(LogPaymentNotifier.class, SlackNotificationConfig.class);

    @Test
    @DisplayName("웹훅 URL 설정이 없으면 LogPaymentNotifier만 주입되고, 슬랙 설정 없이도 기동된다")
    void noWebhookUrlUsesLog() {
        // given // when // then
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PaymentNotifier.class);
            assertThat(context.getBean(PaymentNotifier.class)).isInstanceOf(LogPaymentNotifier.class);
            assertThat(context).doesNotHaveBean(SlackPaymentNotifier.class);
        });
    }

    @ParameterizedTest(name = "웹훅 URL=[{0}]")
    @ValueSource(strings = {"", " ", "   "})
    @DisplayName("웹훅 URL이 빈 문자열이거나 공백뿐이면 LogPaymentNotifier만 주입된다")
    void blankWebhookUrlUsesLog(String webhookUrl) {
        // given
        ApplicationContextRunner blank = withWebhookUrl(webhookUrl);

        // when // then
        blank.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PaymentNotifier.class);
            assertThat(context.getBean(PaymentNotifier.class)).isInstanceOf(LogPaymentNotifier.class);
            assertThat(context).doesNotHaveBean(SlackPaymentNotifier.class);
        });
    }

    @Test
    @DisplayName("웹훅 URL이 있으면 SlackPaymentNotifier만 주입되고 LogPaymentNotifier는 없다")
    void webhookUrlUsesSlack() {
        // given
        ApplicationContextRunner configured = withWebhookUrl("http://localhost:9999/services/T000/B000/XXXX");

        // when // then
        configured.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PaymentNotifier.class);
            assertThat(context.getBean(PaymentNotifier.class)).isInstanceOf(SlackPaymentNotifier.class);
            assertThat(context).doesNotHaveBean(LogPaymentNotifier.class);
        });
    }

    /** 공백을 그대로 넣기 위해 withPropertyValues(값을 trim한다) 대신 프로퍼티 소스를 직접 붙인다. */
    private ApplicationContextRunner withWebhookUrl(String webhookUrl) {
        return runner.withInitializer(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("webhook", Map.of(WEBHOOK_URL, webhookUrl))));
    }
}
