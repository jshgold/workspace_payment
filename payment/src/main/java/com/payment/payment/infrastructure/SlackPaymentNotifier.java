package com.payment.payment.infrastructure;

import java.util.Map;

import com.payment.common.kafka.UnprocessableMessageException;
import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentNotifier;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * 결제 완료 알림을 슬랙 Incoming Webhook으로 보낸다. 고객 결제 완료 알림(문자·알림톡)의 대역이다. (decisions.md "슬랙 알림의 의미")
 * 슬랙 웹훅에는 멱등키가 없어 같은 알림을 두 번 보내면 두 번 찍힌다.
 * <p>
 * 실패는 두 가지로 나눈다. (6-2, decisions.md "슬랙 소비자 실패 처리")
 * <ul>
 *   <li>4xx(429 제외): 그 메시지만의 문제(우리 payload·설정)라 다시 보내도 같다. {@link UnprocessableMessageException} → 소비자가 바로 DLT로 옮긴다.</li>
 *   <li>그 밖(타임아웃·5xx·429·연결 실패): 슬랙 전체의 문제라 뒤 메시지도 실패한다. 그대로 던진다 → 소비자가 그 메시지에서 멈춰 다시 시도한다.</li>
 * </ul>
 */
@RequiredArgsConstructor
public class SlackPaymentNotifier implements PaymentNotifier {

    private final RestClient restClient;
    private final String webhookUrl;

    @Override
    public void notifyPaid(PaymentCompletedEvent event) {
        try {
            restClient.post()
                    .uri(webhookUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("text", message(event)))
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().isSameCodeAs(HttpStatus.TOO_MANY_REQUESTS)) {
                throw e;
            }
            throw new UnprocessableMessageException("슬랙이 알림을 거절했다(" + e.getStatusCode().value() + "). orderId=" + event.orderId(), e);
        }
    }

    static String message(PaymentCompletedEvent event) {
        return "[결제 완료] 주문 %d, 결제 %d, 금액 %,d원".formatted(event.orderId(), event.paymentId(), event.amount());
    }
}
