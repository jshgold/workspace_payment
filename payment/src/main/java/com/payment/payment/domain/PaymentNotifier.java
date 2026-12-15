package com.payment.payment.domain;

/**
 * 결제 완료 알림의 출구. Outbox 워커가 부른다. 웹훅 URL이 있으면 슬랙, 없으면 로그. (phase-06 6-1)
 * 보내지 못했으면 예외를 던진다. 워커가 실패로 세어 다시 보낸다.
 */
public interface PaymentNotifier {

    void notifyPaid(PaymentCompletedEvent event);
}
