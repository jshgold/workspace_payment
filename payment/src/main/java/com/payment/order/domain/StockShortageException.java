package com.payment.order.domain;

import java.util.List;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;

import lombok.Getter;

/**
 * 주문 생성 거절: 주문할 수 없는 상품이 하나 이상 있다. 첫 상품에서 끊지 않고 모두 담는다. (intent.md 5절)
 * 409 {@code STOCK_NOT_AVAILABLE}.
 */
@Getter
public class StockShortageException extends BusinessException {

    private final List<StockShortage> shortages;

    public StockShortageException(List<StockShortage> shortages) {
        super(ErrorCode.STOCK_NOT_AVAILABLE);
        this.shortages = List.copyOf(shortages);
    }
}
