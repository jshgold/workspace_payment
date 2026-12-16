package com.payment.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.Order;
import com.payment.order.domain.OrderItem;
import com.payment.order.domain.OrderItemCancelStatus;
import com.payment.order.domain.OrderRepository;
import com.payment.order.domain.OrderStatus;
import com.payment.order.domain.StockShortage;
import com.payment.order.domain.StockShortageException;
import com.payment.order.domain.StockShortageReason;
import com.payment.order.dto.CreateOrderRequest;
import com.payment.order.dto.CreateOrderRequest.Item;
import com.payment.order.dto.OrderResponse;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductRepository;
import com.payment.product.domain.ProductStatus;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    OrderRepository orderRepository;

    @Mock
    ProductRepository productRepository;

    @InjectMocks
    OrderService orderService;

    private Product product(long id, long price, int stock) {
        Product product = Product.create("상품" + id, price, stock);
        ReflectionTestUtils.setField(product, "id", id);
        return product;
    }

    private CreateOrderRequest request(Item... items) {
        return new CreateOrderRequest(100L, List.of(items));
    }

    @Test
    @DisplayName("상품 2개(1만원×3, 3천원×2) 주문은 상품을 findAllById 한 번으로 읽고, 항목 2개와 서버 계산 금액 3만6천원의 PENDING 주문을 저장해 응답한다")
    void createWithMultipleItems() {
        // given
        given(productRepository.findAllById(List.of(1L, 2L)))
                .willReturn(List.of(product(1L, 10_000, 5), product(2L, 3_000, 5)));
        given(orderRepository.save(any(Order.class))).willAnswer(invocation -> invocation.getArgument(0));

        // when
        OrderResponse response = orderService.create(request(new Item(1L, 3), new Item(2L, 2)));

        // then
        assertThat(response.status()).isEqualTo(OrderStatus.PENDING);
        assertThat(response.totalPrice()).isEqualTo(36_000L);
        assertThat(response.memberId()).isEqualTo(100L);
        assertThat(response.orderNo()).hasSize(36);
        assertThat(response.items())
                .extracting(OrderResponse.ItemResponse::productId, OrderResponse.ItemResponse::quantity,
                        OrderResponse.ItemResponse::unitPrice, OrderResponse.ItemResponse::cancelStatus)
                .containsExactly(
                        tuple(1L, 3, 10_000L, OrderItemCancelStatus.NOT_CANCELED),
                        tuple(2L, 2, 3_000L, OrderItemCancelStatus.NOT_CANCELED));
        verify(productRepository, times(1)).findAllById(anyIterable());
    }

    @Test
    @DisplayName("상품 3개 중 DB에 없는 id가 2개면 PRODUCT_NOT_FOUND(404)이고 메시지에 없는 id가 모두 담기며 저장하지 않는다")
    void createFailsWhenProductMissing() {
        // given
        given(productRepository.findAllById(List.of(1L, 98L, 99L))).willReturn(List.of(product(1L, 10_000, 5)));

        // when // then
        assertThatThrownBy(() -> orderService.create(request(new Item(1L, 1), new Item(98L, 1), new Item(99L, 1))))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PRODUCT_NOT_FOUND);
                    assertThat(e.getMessage()).contains("[98, 99]");
                });
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("없는 상품과 품절 상품이 함께 있으면 품절 목록이 아니라 PRODUCT_NOT_FOUND다 (잘못된 요청이 먼저)")
    void missingProductComesBeforeShortage() {
        // given
        given(productRepository.findAllById(List.of(1L, 99L))).willReturn(List.of(product(1L, 10_000, 0)));

        // when // then
        assertThatThrownBy(() -> orderService.create(request(new Item(1L, 1), new Item(99L, 1))))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PRODUCT_NOT_FOUND));
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("상품 2개(1만원×3, 3천원×2) 주문을 만들면 저장소에 넘긴 Order 자체가 회원 100, 우리 주문 PENDING, 금액 3만6천원, 항목 2개(단가·수량·NOT_CANCELED)를 갖고, 상품은 findAllById로만 읽고 findById는 부르지 않는다")
    void createSavesOrderBuiltFromRequest() {
        // given
        given(productRepository.findAllById(List.of(1L, 2L)))
                .willReturn(List.of(product(1L, 10_000, 5), product(2L, 3_000, 5)));
        given(orderRepository.save(any(Order.class))).willAnswer(invocation -> invocation.getArgument(0));
        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);

        // when
        orderService.create(request(new Item(1L, 3), new Item(2L, 2)));

        // then
        verify(orderRepository, times(1)).save(captor.capture());
        Order saved = captor.getValue();
        assertThat(saved.getMemberId()).isEqualTo(100L);
        assertThat(saved.getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(saved.getTotalPrice()).isEqualTo(36_000L);
        assertThat(saved.getItems())
                .extracting(OrderItem::getProductId, OrderItem::getQuantity, OrderItem::getUnitPrice,
                        OrderItem::getCancelStatus)
                .containsExactly(
                        tuple(1L, 3, 10_000L, OrderItemCancelStatus.NOT_CANCELED),
                        tuple(2L, 2, 3_000L, OrderItemCancelStatus.NOT_CANCELED));
        verify(productRepository, never()).findById(anyLong());
    }

    @Test
    @DisplayName("요청 순서가 [상품 2, 상품 1]이고 DB가 [1, 2] 순서로 돌려줘도 저장된 항목과 응답 항목은 요청 순서 [2, 1]을 따른다")
    void keepsRequestItemOrder() {
        // given
        given(productRepository.findAllById(List.of(2L, 1L)))
                .willReturn(List.of(product(1L, 10_000, 5), product(2L, 3_000, 5)));
        given(orderRepository.save(any(Order.class))).willAnswer(invocation -> invocation.getArgument(0));
        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);

        // when
        OrderResponse response = orderService.create(request(new Item(2L, 2), new Item(1L, 3)));

        // then
        verify(orderRepository).save(captor.capture());
        assertThat(captor.getValue().getItems())
                .extracting(OrderItem::getProductId, OrderItem::getQuantity, OrderItem::getUnitPrice)
                .containsExactly(tuple(2L, 2, 3_000L), tuple(1L, 3, 10_000L));
        assertThat(response.items())
                .extracting(OrderResponse.ItemResponse::productId)
                .containsExactly(2L, 1L);
        assertThat(response.totalPrice()).isEqualTo(36_000L);
    }

    @Test
    @DisplayName("소프트 삭제된 상품은 404가 아니라 NOT_ON_SALE로 품절 목록에 담기고 저장하지 않는다")
    void deletedProductIsNotOnSale() {
        // given
        Product deleted = product(1L, 10_000, 5);
        deleted.delete();
        given(productRepository.findAllById(List.of(1L))).willReturn(List.of(deleted));

        // when // then
        assertThatThrownBy(() -> orderService.create(request(new Item(1L, 1))))
                .isInstanceOfSatisfying(StockShortageException.class, e -> assertThat(e.getShortages())
                        .containsExactly(new StockShortage(1L, 1, 5, StockShortageReason.NOT_ON_SALE)));
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("상품 3개 중 판매중지 1개·재고 부족 1개면 두 상품이 함께 품절 목록에 담겨 STOCK_NOT_AVAILABLE이고 저장하지 않는다")
    void createFailsWithAllShortages() {
        // given
        Product stopped = product(2L, 3_000, 5);
        stopped.changeStatus(ProductStatus.STOPPED);
        given(productRepository.findAllById(List.of(1L, 2L, 3L)))
                .willReturn(List.of(product(1L, 10_000, 5), stopped, product(3L, 5_000, 1)));

        // when // then
        assertThatThrownBy(() -> orderService.create(request(new Item(1L, 1), new Item(2L, 1), new Item(3L, 2))))
                .isInstanceOfSatisfying(StockShortageException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE);
                    assertThat(e.getShortages()).containsExactly(
                            new StockShortage(2L, 1, 5, StockShortageReason.NOT_ON_SALE),
                            new StockShortage(3L, 2, 1, StockShortageReason.OUT_OF_STOCK));
                });
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("같은 상품을 두 번 담으면 IllegalArgumentException(400)이고 저장하지 않는다")
    void createFailsWithDuplicateProduct() {
        // given
        given(productRepository.findAllById(List.of(1L, 1L))).willReturn(List.of(product(1L, 10_000, 10)));

        // when // then
        assertThatThrownBy(() -> orderService.create(request(new Item(1L, 1), new Item(1L, 2))))
                .isInstanceOf(IllegalArgumentException.class);
        verify(orderRepository, never()).save(any());
    }
}
