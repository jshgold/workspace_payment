package com.payment.payment.domain;

/**
 * 결제 시도의 상태. 허용되는 전이는 {@code .harness/state-transitions.md}의 Payment 전이표를 따른다.
 */
public enum PaymentStatus {

    /** PG 승인 요청 중 */
    REQUESTED,

    /** 승인 결과 모름. 대사로 확정한다. */
    UNKNOWN,

    /**
     * 가상계좌 발급됨, 입금 대기. 돈은 아직 들어오지 않았다. (phase-05 5-4)
     * {@code APPROVED}는 "돈이 들어왔다"는 뜻이라 입금 전에는 쓰지 않는다.
     */
    WAITING_FOR_DEPOSIT,

    APPROVED,

    /** 실패 확정. {@code failure_code}에 사유({@code ErrorCode} 이름)를 남긴다. */
    FAILED,

    CANCELED
}
