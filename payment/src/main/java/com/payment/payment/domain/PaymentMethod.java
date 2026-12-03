package com.payment.payment.domain;

/**
 * 결제수단. 고객이 결제창에서 고르고, 승인 요청에 담겨 온다. (phase-05 5-4)
 * 입금 전 취소의 복귀 위치, 입금 후 취소의 환불 계좌 필요 여부가 여기서 갈린다.
 */
public enum PaymentMethod {

    CARD,

    /** 가상계좌. 승인하면 계좌가 발급될 뿐이고, 결제는 고객이 입금해야 끝난다. */
    VIRTUAL_ACCOUNT
}
