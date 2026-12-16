package com.payment.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;

import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.support.IntegrationTestSupport;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

/** Flyway 스키마(V14 order_item 포함)가 ddl-auto: validate를 통과하고, 주문과 항목이 실제 DB에 저장되는지 확인한다. */
@Transactional
class OrderRepositoryTest extends IntegrationTestSupport {

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    ProductRepository productRepository;

    @Autowired
    EntityManager entityManager;

    @Test
    @DisplayName("주문을 저장하면 영속성 컨텍스트를 비운 뒤 DB에서 다시 읽어도 우리 주문 PENDING, 회원 100, 서버 계산 금액 3만원, 주문번호·생성 시각이 기록돼 있다")
    void saveOrder() {
        // given
        Product product = productRepository.save(Product.create("키보드", 10_000, 5));

        // when
        Order saved = orderRepository.saveAndFlush(Order.create(100L, List.of(new OrderLine(product, 3))));
        String orderNo = saved.getOrderNo();
        entityManager.clear();

        // then: 1차 캐시가 아니라 DB에서 읽은 값이다
        Order found = orderRepository.findById(saved.getId()).orElseThrow();
        assertThat(found).isNotSameAs(saved);
        assertThat(found.getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(found.getMemberId()).isEqualTo(100L);
        assertThat(found.getTotalPrice()).isEqualTo(30_000L);
        assertThat(found.getOrderNo()).isEqualTo(orderNo);
        assertThat(found.getCreatedAt()).isNotNull();
    }

    @Test
    @DisplayName("상품 2개 주문을 저장하면 항목 2개가 cascade로 order_item에 저장되고, 영속성 컨텍스트를 비운 뒤 다시 읽어도 단가·수량·cancel_status가 그대로다")
    void saveOrderWithItems() {
        // given
        Product keyboard = productRepository.save(Product.create("키보드", 10_000, 5));
        Product mouse = productRepository.save(Product.create("마우스", 3_000, 5));
        Order order = Order.create(100L, List.of(new OrderLine(keyboard, 3), new OrderLine(mouse, 2)));

        // when
        Long orderId = orderRepository.saveAndFlush(order).getId();
        entityManager.clear();

        // then
        Order found = orderRepository.findById(orderId).orElseThrow();
        assertThat(found.getTotalPrice()).isEqualTo(36_000L);
        assertThat(found.getItems())
                .extracting(OrderItem::getProductId, OrderItem::getQuantity, OrderItem::getUnitPrice,
                        OrderItem::getCancelStatus)
                .containsExactlyInAnyOrder(
                        tuple(keyboard.getId(), 3, 10_000L, OrderItemCancelStatus.NOT_CANCELED),
                        tuple(mouse.getId(), 2, 3_000L, OrderItemCancelStatus.NOT_CANCELED));
    }
}
