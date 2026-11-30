package com.payment.order.domain;

import com.payment.product.domain.Product;

/** 주문 생성 입력 한 줄. 상품과 주문 수량. {@link Order#create(Long, java.util.List)}가 검증한다. */
public record OrderLine(Product product, int quantity) {
}
