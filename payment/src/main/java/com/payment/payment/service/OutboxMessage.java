package com.payment.payment.service;

/** 워커가 보낼 Outbox 행 하나. 트랜잭션 밖(슬랙 호출)으로 엔티티 대신 넘긴다. */
public record OutboxMessage(Long id, Long orderId, String payload) {
}
