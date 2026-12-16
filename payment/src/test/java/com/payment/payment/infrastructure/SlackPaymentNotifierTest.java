package com.payment.payment.infrastructure;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.payment.common.kafka.UnprocessableMessageException;
import com.payment.payment.domain.PaymentCompletedEvent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 슬랙 웹훅 호출(phase-06 6-1)을 WireMock으로 검증한다.
 * 6-2부터 실패를 두 가지로 나눈다(decisions.md "슬랙 소비자 실패 처리"): 4xx(429 제외)는 다시 해도 같아 UnprocessableMessageException(→ DLT),
 * 그 밖(5xx·429·읽기 타임아웃·연결 실패)은 다른 예외(→ 소비자가 그 메시지에서 멈춰 다시 시도).
 */
class SlackPaymentNotifierTest {

    private static final String PATH = "/services/T000/B000/XXXX";
    private static final PaymentCompletedEvent EVENT = new PaymentCompletedEvent(7L, 3L, "payment-key-7", 20_000L);
    private static final Duration READ_TIMEOUT = Duration.ofMillis(300);

    private WireMockServer wireMock;

    @BeforeEach
    void startWireMock() {
        wireMock = new WireMockServer(wireMockConfig().dynamicPort());
        wireMock.start();
    }

    @AfterEach
    void stopWireMock() {
        wireMock.stop();
    }

    @Test
    @DisplayName("슬랙 200 ok: 예외 없이 끝나고, 본문 text에 주문·결제·금액이 담긴 POST가 1번 간다")
    void success() {
        // given
        wireMock.stubFor(post(PATH).willReturn(aResponse().withStatus(200).withBody("ok")));

        // when // then
        assertThatCode(() -> notifier(wireMock.baseUrl() + PATH).notifyPaid(EVENT)).doesNotThrowAnyException();
        wireMock.verify(1, postRequestedFor(urlEqualTo(PATH))
                .withRequestBody(equalToJson("{\"text\":\"[결제 완료] 주문 7, 결제 3, 금액 20,000원\"}")));
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {400, 403, 404, 410})
    @DisplayName("슬랙이 4xx(429 제외)로 거절하면 UnprocessableMessageException을 던진다(요청은 실제로 1번 나감). 다시 보내도 같으므로 소비자가 바로 DLT로 옮긴다")
    void clientErrorIsUnprocessable(int status) {
        // given
        wireMock.stubFor(post(PATH).willReturn(aResponse().withStatus(status).withBody("invalid_payload")));

        // when // then
        assertThatThrownBy(() -> notifier(wireMock.baseUrl() + PATH).notifyPaid(EVENT))
                .isInstanceOf(UnprocessableMessageException.class);
        wireMock.verify(1, postRequestedFor(urlEqualTo(PATH)));
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {429, 500, 503})
    @DisplayName("슬랙이 한도 초과(429)·장애(5xx)로 응답하면 UnprocessableMessageException이 아닌 예외를 던진다(요청은 실제로 1번 나감). 소비자가 그 메시지에서 멈춰 다시 보낸다")
    void transientErrorIsRetryable(int status) {
        // given
        wireMock.stubFor(post(PATH).willReturn(aResponse().withStatus(status).withBody("error")));

        // when // then
        assertThatThrownBy(() -> notifier(wireMock.baseUrl() + PATH).notifyPaid(EVENT))
                .isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(UnprocessableMessageException.class);
        wireMock.verify(1, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    @DisplayName("슬랙이 읽기 타임아웃(300ms)보다 늦게 응답하면 기다리지 않고 다시 시도할 예외를 던진다(요청은 실제로 1번 나감)")
    void readTimeoutThrows() {
        // given
        wireMock.stubFor(post(PATH).willReturn(aResponse().withStatus(200).withFixedDelay(1_000)));

        // when // then
        assertThatThrownBy(() -> notifier(wireMock.baseUrl() + PATH).notifyPaid(EVENT))
                .isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(UnprocessableMessageException.class);
        wireMock.verify(1, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    @DisplayName("아무도 듣지 않는 포트(연결 실패)면 다시 시도할 예외를 던진다")
    void connectionRefusedThrows() throws IOException {
        // given
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        // when // then
        assertThatThrownBy(() -> notifier("http://localhost:" + closedPort + PATH).notifyPaid(EVENT))
                .isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(UnprocessableMessageException.class);
    }

    private static SlackPaymentNotifier notifier(String webhookUrl) {
        return new SlackNotificationConfig().slackPaymentNotifier(
                new SlackNotificationProperties(webhookUrl, Duration.ofSeconds(1), READ_TIMEOUT));
    }
}
