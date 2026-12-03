package com.payment.payment.domain;

/**
 * PG 승인 결과. approvedAmount는 PG가 실제로 승인한 금액이며, 서버 계산 금액과 반드시 비교해야 한다. (3-3)
 * <ul>
 *   <li>{@code status}: {@link PgPaymentStatus#DONE}(결제 완료) 또는 {@link PgPaymentStatus#WAITING_FOR_DEPOSIT}
 *       (가상계좌 발급, 입금 대기). 그 밖의 상태는 결과를 모르는 것이라 클라이언트가 결과로 돌려주지 않는다.</li>
 *   <li>{@code method}: PG 응답의 결제수단. 우리 결제수단에 없는 값(예: 토스 {@code 간편결제})이면 null이다.
 *       요청의 결제수단과 다를 때의 처리는 결과를 반영하는 쪽이 정한다. (phase-05 5-4)</li>
 *   <li>{@code virtualAccount}: {@code WAITING_FOR_DEPOSIT}일 때만 있고 항상 채워져 있다.
 *       계좌가 없으면 고객이 입금할 수 없으므로 클라이언트는 이런 응답을 결과 모름으로 분류한다.</li>
 * </ul>
 */
public record PgApproveResult(String pgTransactionId, long approvedAmount, PgPaymentStatus status,
                              PaymentMethod method, PgVirtualAccount virtualAccount) {

    public PgApproveResult {
        if (status != PgPaymentStatus.DONE && status != PgPaymentStatus.WAITING_FOR_DEPOSIT) {
            throw new IllegalArgumentException("승인 결과 상태는 DONE 또는 WAITING_FOR_DEPOSIT이어야 합니다. status=" + status);
        }
        if (status == PgPaymentStatus.WAITING_FOR_DEPOSIT && virtualAccount == null) {
            throw new IllegalArgumentException("입금 대기 승인 결과에는 가상계좌 정보가 있어야 합니다.");
        }
        if (status == PgPaymentStatus.DONE && virtualAccount != null) {
            throw new IllegalArgumentException("결제 완료 승인 결과에는 가상계좌 정보가 없어야 합니다.");
        }
    }

    /** 결제 완료(카드 등). */
    public static PgApproveResult done(String pgTransactionId, long approvedAmount, PaymentMethod method) {
        return new PgApproveResult(pgTransactionId, approvedAmount, PgPaymentStatus.DONE, method, null);
    }

    /** 가상계좌 발급, 입금 대기. */
    public static PgApproveResult waitingForDeposit(String pgTransactionId, long approvedAmount, PaymentMethod method,
                                                    PgVirtualAccount virtualAccount) {
        return new PgApproveResult(pgTransactionId, approvedAmount, PgPaymentStatus.WAITING_FOR_DEPOSIT, method,
                virtualAccount);
    }

    public boolean isWaitingForDeposit() {
        return status == PgPaymentStatus.WAITING_FOR_DEPOSIT;
    }
}
