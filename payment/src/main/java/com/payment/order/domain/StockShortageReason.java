package com.payment.order.domain;

/** 주문 생성 때 주문할 수 없는 상품의 사유. */
public enum StockShortageReason {

    /** 판매중이지만 재고가 요청 수량보다 적다. */
    OUT_OF_STOCK,

    /** 품절·판매중지·소프트 삭제된 상품. */
    NOT_ON_SALE
}
