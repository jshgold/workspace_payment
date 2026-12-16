package com.payment.payment.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.common.exception.GlobalExceptionHandler;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.dto.VirtualAccountResponse;
import com.payment.payment.facade.PaymentFacade;
import com.payment.payment.domain.PaymentMethod;

import java.time.LocalDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(PaymentController.class)
@Import(GlobalExceptionHandler.class)
class PaymentControllerTest {

    private static final String URL = "/api/orders/1/payments/approve";
    private static final String BODY = """
            {"amount": 20000, "paymentKey": "payment-key-1", "method": "CARD"}
            """;

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    PaymentFacade paymentFacade;

    @Test
    @DisplayName("올바른 요청이면 200과 결제 결과를 응답하고 헤더의 키와 본문의 금액을 Facade에 넘긴다")
    void approveSuccess() throws Exception {
        // given
        given(paymentFacade.approve(1L, "key-1", 20_000L, "payment-key-1", PaymentMethod.CARD))
                .willReturn(new PaymentResponse(1L, 10L, "payment-key-1", 20_000L, OrderStatus.PAID, PaymentStatus.APPROVED, null));

        // when // then
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("PAID"))
                .andExpect(jsonPath("$.amount").value(20000))
                .andExpect(jsonPath("$.paymentStatus").value("APPROVED"))
                .andExpect(jsonPath("$.virtualAccount").doesNotExist());
    }

    @Test
    @DisplayName("Idempotency-Key 헤더가 없으면 400이고 Facade를 호출하지 않는다")
    void missingKeyHeader() throws Exception {
        // when // then
        mockMvc.perform(post(URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadRequest());
        verify(paymentFacade, never()).approve(anyLong(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("Idempotency-Key가 공백이거나 100자를 넘으면 400이다")
    void invalidKeyHeader() throws Exception {
        // when // then
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", " ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "k".repeat(101))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadRequest());
        verify(paymentFacade, never()).approve(anyLong(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("금액이 없거나 0 이하이면 (결제 키·결제수단은 올바름) 400이고 Facade를 호출하지 않는다")
    void invalidAmount() throws Exception {
        // when // then
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"paymentKey": "payment-key-1", "method": "CARD"}
                                """))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 0, "paymentKey": "payment-key-1", "method": "CARD"}
                                """))
                .andExpect(status().isBadRequest());
        verify(paymentFacade, never()).approve(anyLong(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("결제 키(paymentKey)가 없거나 공백이거나 200자를 넘으면 (금액·결제수단은 올바름) 400이고 Facade를 호출하지 않는다")
    void invalidPaymentKey() throws Exception {
        // given
        String missing = """
                {"amount": 20000, "method": "CARD"}
                """;
        String blank = """
                {"amount": 20000, "paymentKey": " ", "method": "CARD"}
                """;
        String tooLong = "{\"amount\": 20000, \"paymentKey\": \"" + "p".repeat(201) + "\", \"method\": \"CARD\"}";

        // when // then
        for (String body : new String[] {missing, blank, tooLong}) {
            mockMvc.perform(post(URL)
                            .header("Idempotency-Key", "key-1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
        verify(paymentFacade, never()).approve(anyLong(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("결제수단(method)이 없거나 CARD·VIRTUAL_ACCOUNT가 아니면 400이고 Facade를 호출하지 않는다")
    void invalidMethod() throws Exception {
        // given
        String missing = """
                {"amount": 20000, "paymentKey": "payment-key-1"}
                """;
        String unknown = """
                {"amount": 20000, "paymentKey": "payment-key-1", "method": "PHONE"}
                """;

        // when // then
        for (String body : new String[] {missing, unknown}) {
            mockMvc.perform(post(URL)
                            .header("Idempotency-Key", "key-1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
        verify(paymentFacade, never()).approve(anyLong(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("가상계좌 결제 요청이면 method=VIRTUAL_ACCOUNT를 Facade에 그대로 넘기고, 응답에 입금할 계좌(은행·계좌번호·기한)를 담는다")
    void passesVirtualAccountMethod() throws Exception {
        // given
        given(paymentFacade.approve(1L, "key-1", 20_000L, "payment-key-1", PaymentMethod.VIRTUAL_ACCOUNT))
                .willReturn(new PaymentResponse(1L, 10L, "payment-key-1", 20_000L,
                        OrderStatus.WAITING_FOR_DEPOSIT, PaymentStatus.WAITING_FOR_DEPOSIT,
                        new VirtualAccountResponse("20", "X6000000000000", LocalDateTime.of(2026, 12, 5, 10, 0))));

        // when // then
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 20000, "paymentKey": "payment-key-1", "method": "VIRTUAL_ACCOUNT"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("WAITING_FOR_DEPOSIT"))
                .andExpect(jsonPath("$.paymentStatus").value("WAITING_FOR_DEPOSIT"))
                .andExpect(jsonPath("$.virtualAccount.bankCode").value("20"))
                .andExpect(jsonPath("$.virtualAccount.accountNumber").value("X6000000000000"))
                .andExpect(jsonPath("$.virtualAccount.dueDate").value("2026-12-05T10:00:00"))
                .andExpect(jsonPath("$.virtualAccount.secret").doesNotExist());
    }

    @Test
    @DisplayName("같은 키의 첫 요청이 처리 중이면 409와 PAYMENT_IN_PROGRESS 코드를 응답한다")
    void inProgress() throws Exception {
        // given
        given(paymentFacade.approve(any(), any(), anyLong(), any(), any()))
                .willThrow(new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS));

        // when // then
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_006"));
    }

    @Test
    @DisplayName("승인 서킷이 열려 Facade가 PAYMENT_GATEWAY_UNAVAILABLE로 거절하면 503과 코드 PAYMENT_017을 응답한다")
    void circuitOpenIsServiceUnavailable() throws Exception {
        // given
        given(paymentFacade.approve(any(), any(), anyLong(), any(), any()))
                .willThrow(new BusinessException(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE));

        // when // then
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_017"));
    }
}
