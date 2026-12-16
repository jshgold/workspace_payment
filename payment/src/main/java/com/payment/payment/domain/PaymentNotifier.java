package com.payment.payment.domain;

/**
 * 결제 완료 알림의 출구. 슬랙 소비자 그룹({@code PaymentCompletedSlackConsumer})이 부른다. 웹훅 URL이 있으면 슬랙, 없으면 로그. (phase-06 6-1, 6-2에서 워커 → 소비자)
 * 보내지 못했으면 예외를 던진다. 소비자가 그 메시지에서 멈춰 다시 보낸다(다시 해도 같은 실패면 {@code UnprocessableMessageException}).
 */
public interface PaymentNotifier {

    void notifyPaid(PaymentCompletedEvent event);
}
