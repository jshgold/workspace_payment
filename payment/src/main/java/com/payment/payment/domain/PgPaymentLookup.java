package com.payment.payment.domain;

/**
 * PG 결제 조회 결과. 대사가 승인 여부와 금액을 서버 기록과 비교하는 데 쓴다. (phase-04 4-4)
 *
 * @param status         PG가 알고 있는 결제 상태
 * @param totalAmount    PG가 알고 있는 결제 금액. 대사는 승인 여부뿐 아니라 이 금액도 서버 금액과 비교한다.
 * @param method         PG 응답의 결제수단. 응답에 없거나 우리 결제수단에 없는 값이면 null (phase-05 5-4)
 * @param virtualAccount 응답에 가상계좌 정보가 온전히 있으면 그 값, 아니면 null. 조회 응답에는 {@code secret}이 없다. (5-4)
 */
public record PgPaymentLookup(PgPaymentStatus status, long totalAmount, PaymentMethod method,
                              PgVirtualAccount virtualAccount) {

    public PgPaymentLookup {
        if (status == null) {
            throw new IllegalArgumentException("PG 결제 상태는 필수입니다.");
        }
    }

    /** 결제수단·가상계좌 정보 없이 상태와 금액만 아는 조회 결과. */
    public PgPaymentLookup(PgPaymentStatus status, long totalAmount) {
        this(status, totalAmount, null, null);
    }
}
