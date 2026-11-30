package com.payment.payment.service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderItem;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 주문 항목의 상품 행을 잠그고 재고를 차감·복구하는 공통 경로. (phase-05 5-3)
 * <p>
 * 차감(결제 시작)과 모든 복구(승인 실패, 취소 완료, 승인 대사, 취소 대사)가 이 클래스로만 상품을 잠근다.
 * 잠금 순서는 <b>orders → 상품 id 오름차순</b>이다. 호출자가 주문 행을 먼저 잠근 뒤 부른다.
 * 경로마다 잠그는 순서가 다르면 서로 다른 순서로 상품을 담은 주문끼리 데드락이 난다. (intent.md 5절, docs/lock-comparison.md 5절)
 * <p>
 * 호출자 트랜잭션 안에서만 쓴다({@code MANDATORY}). 락은 호출자 트랜잭션이 커밋할 때 풀린다.
 */
@Service
@RequiredArgsConstructor
public class OrderStockService {

    private final ProductRepository productRepository;

    /**
     * 주문의 모든 상품 행을 id 오름차순으로 한 번에 잠근다.
     * 하나라도 없으면 PRODUCT_NOT_FOUND다. (상품은 소프트 삭제라 정상 흐름에서는 생기지 않는다)
     *
     * @return 상품 id → 잠근 상품
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<Long, Product> lockProducts(Order order) {
        List<Long> productIds = order.getItems().stream()
                .map(OrderItem::getProductId)
                .sorted()
                .toList();
        Map<Long, Product> products = productRepository.findAllByIdInForUpdate(productIds).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));
        if (products.size() != productIds.size()) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
        }
        return products;
    }

    /** 주문의 모든 항목 재고를 복구한다. 상품 행을 id 오름차순으로 잠근 뒤 항목마다 수량만큼 늘린다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void restore(Order order) {
        Map<Long, Product> products = lockProducts(order);
        order.getItems().forEach(item -> products.get(item.getProductId()).increaseStock(item.getQuantity()));
    }
}
