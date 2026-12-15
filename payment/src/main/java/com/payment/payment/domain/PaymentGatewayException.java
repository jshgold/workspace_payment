package com.payment.payment.domain;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;

/**
 * 우리 쪽 연동 문제(잘못된 시크릿 키, 허용되지 않은 IP 등)로 PG가 요청 자체를 받아주지 않았다.
 * 승인 단계까지 가지 못했으므로 돈은 나가지 않았다. 구매자의 "카드 거절"이 아니라 운영자가 고쳐야 하는 문제라서
 * {@link PaymentDeclinedException}과 구분한다. 연결이 맺어지지 않은 네트워크 실패(연결 거부, 연결 타임아웃)도 여기에 속한다.
 * (둘 다 돈이 나가지 않은 것이 확정된 실패라 주문은 FAILED로 끝난다)
 * <p>
 * 둘은 승인 서킷 브레이커에서 갈린다. 연결 실패는 PG가 응답하지 않은 것이라 실패로 세고, 키 오류는 PG가 응답한 것이라
 * 세지 않는다. (phase-05 5-5)
 */
public class PaymentGatewayException extends BusinessException {

    /** 연결 실패를 알릴 때 쓰는 우리 쪽 코드. (PG가 준 코드가 아니다) */
    public static final String CONNECTION_FAILED = "CONNECTION_FAILED";

    private final String pgErrorCode;

    public PaymentGatewayException(String pgErrorCode) {
        super(ErrorCode.PAYMENT_GATEWAY_ERROR, ErrorCode.PAYMENT_GATEWAY_ERROR.getMessage() + " (PG 코드: " + pgErrorCode + ")");
        this.pgErrorCode = pgErrorCode;
    }

    /** 연결이 맺어지지 않아 요청이 PG에 닿지 않았다. PG가 응답하지 않은 것이다. */
    public boolean isConnectionFailure() {
        return CONNECTION_FAILED.equals(pgErrorCode);
    }
}
