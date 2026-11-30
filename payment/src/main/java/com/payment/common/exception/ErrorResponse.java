package com.payment.common.exception;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.springframework.validation.FieldError;

public record ErrorResponse(
        String code,
        String message,
        List<FieldViolation> errors,
        /** 주문 생성 때 주문할 수 없는 상품 목록. 비어 있으면 응답에서 생략한다. (intent.md 5절) */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<StockShortageView> stockShortages
) {

    public record FieldViolation(String field, String reason) {

        public static FieldViolation from(FieldError fieldError) {
            return new FieldViolation(fieldError.getField(), fieldError.getDefaultMessage());
        }
    }

    /**
     * 주문할 수 없는 상품 하나. {@code availableStock}은 락 없이 읽은 값이라 응답 시점에 이미 낡았을 수 있다.
     *
     * @param reason {@code OUT_OF_STOCK}(재고 부족) / {@code NOT_ON_SALE}(품절·판매중지·삭제)
     */
    public record StockShortageView(Long productId, int requestedQuantity, int availableStock, String reason) {
    }

    public static ErrorResponse of(ErrorCode errorCode) {
        return new ErrorResponse(errorCode.getCode(), errorCode.getMessage(), List.of(), List.of());
    }

    public static ErrorResponse of(ErrorCode errorCode, String message) {
        return new ErrorResponse(errorCode.getCode(), message, List.of(), List.of());
    }

    public static ErrorResponse of(ErrorCode errorCode, List<FieldViolation> errors) {
        return new ErrorResponse(errorCode.getCode(), errorCode.getMessage(), errors, List.of());
    }

    public static ErrorResponse ofStockShortages(ErrorCode errorCode, List<StockShortageView> stockShortages) {
        return new ErrorResponse(errorCode.getCode(), errorCode.getMessage(), List.of(), stockShortages);
    }
}
