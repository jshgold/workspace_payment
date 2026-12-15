package com.payment.common.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    // 공통
    INVALID_INPUT(HttpStatus.BAD_REQUEST, "COMMON_001", "입력값이 올바르지 않습니다."),
    INVALID_REQUEST_FORMAT(HttpStatus.BAD_REQUEST, "COMMON_002", "요청 형식이 올바르지 않습니다."),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "COMMON_003", "요청한 리소스를 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "COMMON_004", "지원하지 않는 HTTP 메서드입니다."),
    STATE_CONFLICT(HttpStatus.CONFLICT, "COMMON_005", "현재 상태에서는 처리할 수 없는 요청입니다."),
    LOCK_ACQUISITION_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "COMMON_006", "요청이 몰려 처리하지 못했습니다. 잠시 후 다시 시도해주세요."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "COMMON_999", "서버 내부 오류가 발생했습니다."),

    // 상품
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "PRODUCT_001", "상품을 찾을 수 없습니다."),
    STOCK_NOT_AVAILABLE(HttpStatus.CONFLICT, "PRODUCT_002", "재고가 부족하거나 판매할 수 없는 상품입니다."),

    // 주문
    ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "ORDER_001", "주문을 찾을 수 없습니다."),
    ORDER_NOT_PAYABLE(HttpStatus.CONFLICT, "ORDER_002", "결제할 수 없는 주문입니다. 새 주문으로 결제해주세요."),
    ORDER_ALREADY_CANCELED(HttpStatus.CONFLICT, "ORDER_003", "이미 취소된 주문입니다."),
    ORDER_NOT_CANCELABLE(HttpStatus.CONFLICT, "ORDER_004", "취소할 수 없는 주문입니다."),

    // 결제 (PG)
    PAYMENT_AMOUNT_MISMATCH(HttpStatus.CONFLICT, "PAYMENT_004", "결제 승인 금액이 주문 금액과 일치하지 않습니다."),
    PAYMENT_REQUEST_AMOUNT_MISMATCH(HttpStatus.BAD_REQUEST, "PAYMENT_005", "요청 금액이 주문 금액과 일치하지 않습니다."),
    PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT, "PAYMENT_006", "같은 요청이 처리 중입니다. 같은 멱등키로 잠시 후 다시 확인해주세요."),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "PAYMENT_007", "같은 멱등키로 다른 내용의 요청이 왔습니다."),
    PAYMENT_DECLINED(HttpStatus.PAYMENT_REQUIRED, "PAYMENT_001", "결제가 거절되었습니다."),
    PAYMENT_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "PAYMENT_002", "결제사 응답이 지연되어 결제 결과를 확인할 수 없습니다."),
    PAYMENT_CANCEL_FAILED(HttpStatus.BAD_GATEWAY, "PAYMENT_003", "결제 취소에 실패했습니다."),
    PAYMENT_GATEWAY_ERROR(HttpStatus.BAD_GATEWAY, "PAYMENT_008", "결제 서비스 연동에 문제가 있어 결제를 진행할 수 없습니다. 결제는 승인되지 않았습니다."),
    PAYMENT_CANCEL_DECLINED(HttpStatus.CONFLICT, "PAYMENT_009", "결제사가 취소를 거절했습니다. 결제는 취소되지 않았습니다."),
    PAYMENT_CANCEL_UNKNOWN(HttpStatus.GATEWAY_TIMEOUT, "PAYMENT_010", "결제사 응답이 지연되어 취소 결과를 확인하고 있습니다."),
    PAYMENT_CANCEL_GATEWAY_ERROR(HttpStatus.BAD_GATEWAY, "PAYMENT_011", "결제 서비스 연동에 문제가 있어 취소를 진행할 수 없습니다. 결제는 취소되지 않았습니다."),
    /** 대사가 PG 조회로 승인되지 않았음을 확인해 실패로 확정했다. (4-4) */
    PAYMENT_NOT_APPROVED(HttpStatus.CONFLICT, "PAYMENT_012", "결제가 승인되지 않았습니다. 새 주문으로 다시 결제해주세요."),
    /** 대사가 PG 조회로 취소되지 않았음을 확인해 취소 시도를 실패로 확정했다. (4-4) */
    PAYMENT_CANCEL_NOT_APPLIED(HttpStatus.CONFLICT, "PAYMENT_013", "취소가 처리되지 않았습니다. 결제는 취소되지 않았으니 다시 취소해주세요."),
    /** 가상계좌 입금 기한이 지나 결제가 실패로 끝났다. (phase-05 5-4, Payment {@code failure_code}) */
    VIRTUAL_ACCOUNT_EXPIRED(HttpStatus.CONFLICT, "PAYMENT_014", "가상계좌 입금 기한이 지났습니다. 새 주문으로 다시 결제해주세요."),
    /** 입금 전 취소 요청인데 입금 확인 중이다(웹훅 확인 요청 또는 입금 대사가 DONE을 봄). 시도가 아니므로 기록하지 않는다. (5-4 결정 8) */
    DEPOSIT_CHECK_IN_PROGRESS(HttpStatus.CONFLICT, "PAYMENT_015", "입금을 확인하고 있습니다. 잠시 후 다시 확인해주세요."),
    /** 입금된 가상계좌 결제를 환불 계좌 없이 취소하려 했다. PG를 부르지 않고 시도로 기록하지 않는다. (5-4 결정 10) */
    REFUND_ACCOUNT_REQUIRED(HttpStatus.BAD_REQUEST, "PAYMENT_016", "입금된 가상계좌 결제를 취소하려면 환불받을 계좌가 필요합니다."),
    /** 승인 서킷 브레이커가 열려 토스를 부르지 않고 거절했다. 시도로 기록하지 않으므로 우리 주문은 PENDING 그대로다. (5-5) */
    PAYMENT_GATEWAY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_017", "결제사 장애로 지금은 결제할 수 없습니다. 결제는 진행되지 않았습니다. 잠시 후 다시 시도해주세요.");

    private final HttpStatus status;
    private final String code;
    private final String message;
}
