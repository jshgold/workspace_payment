package com.payment.common.kafka;

/**
 * 토픽과 소비자 그룹 이름. (phase-06 6-2, decisions.md "Kafka 구성")
 * 토픽은 사건 단위 하나, 받는 쪽은 소비자 그룹으로 나눈다. 그룹마다 offset을 따로 가져 한 그룹이 막혀도 다른 그룹은 진행한다.
 */
public final class KafkaTopics {

    /** 결제 완료 사건. 키는 주문 id, 값은 Outbox {@code payload}(JSON) 그대로. */
    public static final String PAYMENT_COMPLETED = "payment-completed";

    /** 다시 처리해도 같은 결과인 메시지(슬랙 4xx, 읽을 수 없는 payload)를 옮겨 두는 곳. 사람이 원인을 고친 뒤 다시 보낸다. */
    public static final String PAYMENT_COMPLETED_DLT = PAYMENT_COMPLETED + ".DLT";

    public static final String SLACK_NOTIFIER_GROUP = "slack-notifier";
    public static final String DELIVERY_GROUP = "delivery";

    private KafkaTopics() {
    }
}
