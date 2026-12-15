package com.payment.payment.infrastructure;

import java.util.Map;

import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentNotifier;

import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * 결제 완료 알림을 슬랙 Incoming Webhook으로 보낸다. 고객 결제 완료 알림(문자·알림톡)의 대역이다. (decisions.md "슬랙 알림의 의미")
 * 2xx가 아니거나 타임아웃·연결 실패면 예외를 던진다. 종류는 나누지 않고 워커가 실패로 세어 다시 보낸다.
 * 슬랙 웹훅에는 멱등키가 없어 같은 알림을 두 번 보내면 두 번 찍힌다.
 */
@RequiredArgsConstructor
public class SlackPaymentNotifier implements PaymentNotifier {

    private final RestClient restClient;
    private final String webhookUrl;

    @Override
    public void notifyPaid(PaymentCompletedEvent event) {
        restClient.post()
                .uri(webhookUrl)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("text", message(event)))
                .retrieve()
                .toBodilessEntity();
    }

    static String message(PaymentCompletedEvent event) {
        return "[결제 완료] 주문 %d, 결제 %d, 금액 %,d원".formatted(event.orderId(), event.paymentId(), event.amount());
    }
}
