package com.payment.order.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import static org.hamcrest.Matchers.hasItem;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import com.payment.common.exception.GlobalExceptionHandler;
import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.OrderItemCancelStatus;
import com.payment.order.domain.OrderStatus;
import com.payment.order.domain.StockShortage;
import com.payment.order.domain.StockShortageException;
import com.payment.order.domain.StockShortageReason;
import com.payment.order.dto.CreateOrderRequest;
import com.payment.order.dto.OrderResponse;
import com.payment.order.service.OrderService;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(OrderController.class)
@Import(GlobalExceptionHandler.class)
class OrderControllerTest {

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    OrderService orderService;

    @Test
    @DisplayName("상품 2개 요청이면 201과 Location 헤더, 항목 2개가 담긴 PENDING 주문을 응답한다")
    void createSuccess() throws Exception {
        // given
        given(orderService.create(any(CreateOrderRequest.class)))
                .willReturn(new OrderResponse(1L, "0190aaaa-bbbb-7ccc-8ddd-eeeeffff0001", 100L,
                        List.of(new OrderResponse.ItemResponse(1L, 2, 10_000L, OrderItemCancelStatus.NOT_CANCELED),
                                new OrderResponse.ItemResponse(2L, 1, 3_000L, OrderItemCancelStatus.NOT_CANCELED)),
                        23_000L, OrderStatus.PENDING, LocalDateTime.now()));

        // when // then
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"memberId": 100, "items": [{"productId": 1, "quantity": 2}, {"productId": 2, "quantity": 1}]}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/orders/1"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.orderNo").value("0190aaaa-bbbb-7ccc-8ddd-eeeeffff0001"))
                .andExpect(jsonPath("$.totalPrice").value(23000))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].productId").value(1))
                .andExpect(jsonPath("$.items[0].unitPrice").value(10000))
                .andExpect(jsonPath("$.items[0].cancelStatus").value("NOT_CANCELED"));
    }

    @Test
    @DisplayName("요청 JSON(회원 100, [상품 2 × 3개, 상품 1 × 1개])이 CreateOrderRequest로 그대로 바인딩돼 서비스에 한 번 넘어간다 (항목 순서 유지)")
    void createBindsRequest() throws Exception {
        // given
        given(orderService.create(any(CreateOrderRequest.class)))
                .willReturn(new OrderResponse(1L, "0190aaaa-bbbb-7ccc-8ddd-eeeeffff0001", 100L,
                        List.of(new OrderResponse.ItemResponse(2L, 3, 3_000L, OrderItemCancelStatus.NOT_CANCELED),
                                new OrderResponse.ItemResponse(1L, 1, 10_000L, OrderItemCancelStatus.NOT_CANCELED)),
                        19_000L, OrderStatus.PENDING, LocalDateTime.now()));
        ArgumentCaptor<CreateOrderRequest> captor = ArgumentCaptor.forClass(CreateOrderRequest.class);

        // when
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"memberId": 100, "items": [{"productId": 2, "quantity": 3}, {"productId": 1, "quantity": 1}]}
                                """))
                .andExpect(status().isCreated());

        // then
        verify(orderService).create(captor.capture());
        CreateOrderRequest bound = captor.getValue();
        assertThat(bound.memberId()).isEqualTo(100L);
        assertThat(bound.items())
                .extracting(CreateOrderRequest.Item::productId, CreateOrderRequest.Item::quantity)
                .containsExactly(tuple(2L, 3), tuple(1L, 1));
    }

    @Test
    @DisplayName("같은 상품을 두 번 담아 도메인이 IllegalArgumentException을 던지면 400 INVALID_INPUT이고 메시지에 도메인 사유가 담기며 stockShortages는 없다")
    void createDuplicateProduct() throws Exception {
        // given
        given(orderService.create(any(CreateOrderRequest.class)))
                .willThrow(new IllegalArgumentException("같은 상품을 한 주문에 두 번 담을 수 없습니다. 상품 ID: 1"));

        // when // then
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"memberId": 100, "items": [{"productId": 1, "quantity": 1}, {"productId": 1, "quantity": 2}]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_INPUT.getCode()))
                .andExpect(jsonPath("$.message").value("같은 상품을 한 주문에 두 번 담을 수 없습니다. 상품 ID: 1"))
                .andExpect(jsonPath("$.stockShortages").doesNotExist());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRequests")
    @DisplayName("회원 ID 누락, 항목 없음·빈 목록·21개, 항목 안의 상품 ID 누락·수량 0은 400이고 서비스를 호출하지 않는다")
    void createInvalid(String name, String body, String field) throws Exception {
        // when // then
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_INPUT.getCode()))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)))
                .andExpect(jsonPath("$.stockShortages").doesNotExist());
        verify(orderService, never()).create(any());
    }

    static Stream<Arguments> invalidRequests() {
        String item = "{\"productId\": 1, \"quantity\": 1}";
        String twentyOne = String.join(",", Collections.nCopies(21, item));
        return Stream.of(
                Arguments.of("회원 ID 누락", "{\"items\": [" + item + "]}", "memberId"),
                Arguments.of("items 누락", "{\"memberId\": 100}", "items"),
                Arguments.of("items 빈 목록", "{\"memberId\": 100, \"items\": []}", "items"),
                Arguments.of("items 21개", "{\"memberId\": 100, \"items\": [" + twentyOne + "]}", "items"),
                Arguments.of("상품 ID 누락", "{\"memberId\": 100, \"items\": [{\"quantity\": 1}]}", "items[0].productId"),
                Arguments.of("두 번째 항목 수량 0", "{\"memberId\": 100, \"items\": [" + item
                        + ", {\"productId\": 2, \"quantity\": 0}]}", "items[1].quantity"));
    }

    @Test
    @DisplayName("주문할 수 없는 상품이 2개면 409 STOCK_NOT_AVAILABLE과 stockShortages에 두 상품의 id·요청 수량·현재 재고·사유를 응답한다")
    void createStockShortage() throws Exception {
        // given
        given(orderService.create(any(CreateOrderRequest.class)))
                .willThrow(new StockShortageException(List.of(
                        new StockShortage(2L, 3, 1, StockShortageReason.OUT_OF_STOCK),
                        new StockShortage(3L, 1, 0, StockShortageReason.NOT_ON_SALE))));

        // when // then
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"memberId": 100, "items": [{"productId": 1, "quantity": 1}, {"productId": 2, "quantity": 3}, {"productId": 3, "quantity": 1}]}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.STOCK_NOT_AVAILABLE.getCode()))
                .andExpect(jsonPath("$.stockShortages.length()").value(2))
                .andExpect(jsonPath("$.stockShortages[0].productId").value(2))
                .andExpect(jsonPath("$.stockShortages[0].requestedQuantity").value(3))
                .andExpect(jsonPath("$.stockShortages[0].availableStock").value(1))
                .andExpect(jsonPath("$.stockShortages[0].reason").value("OUT_OF_STOCK"))
                .andExpect(jsonPath("$.stockShortages[1].productId").value(3))
                .andExpect(jsonPath("$.stockShortages[1].reason").value("NOT_ON_SALE"));
    }

    @Test
    @DisplayName("없는 상품 id가 있으면 404 PRODUCT_NOT_FOUND이고 stockShortages는 응답에 없다")
    void createProductNotFound() throws Exception {
        // given
        given(orderService.create(any(CreateOrderRequest.class)))
                .willThrow(new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "상품을 찾을 수 없습니다. 상품 ID: [99]"));

        // when // then
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"memberId": 100, "items": [{"productId": 99, "quantity": 1}]}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.PRODUCT_NOT_FOUND.getCode()))
                .andExpect(jsonPath("$.stockShortages").doesNotExist());
    }
}
