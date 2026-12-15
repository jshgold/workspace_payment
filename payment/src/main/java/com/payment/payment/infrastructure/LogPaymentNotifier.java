package com.payment.payment.infrastructure;

import com.payment.payment.domain.PaymentCompletedEvent;
import com.payment.payment.domain.PaymentNotifier;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/** 슬랙 웹훅 URL이 없을 때(로컬·테스트) 슬랙 대신 로그 한 줄로 받는다. (decisions.md "웹훅 URL이 없을 때의 알림") */
@Slf4j
@Component
@ConditionalOnExpression("!(" + SlackNotificationConfig.WEBHOOK_URL_PRESENT + ")")
public class LogPaymentNotifier implements PaymentNotifier {

    @Override
    public void notifyPaid(PaymentCompletedEvent event) {
        log.info("[결제 완료 알림] orderId={}, paymentId={}, paymentKey={}, amount={}",
                event.orderId(), event.paymentId(), event.paymentKey(), event.amount());
    }
}
