package com.payment.payment.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.order.domain.OrderStatus;
import com.payment.payment.domain.PaymentClient;
import com.payment.payment.domain.PaymentDeclinedException;
import com.payment.payment.domain.PaymentGatewayException;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PaymentStatus;
import com.payment.payment.domain.PaymentTimeoutException;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.service.PaymentStateService;
import com.payment.payment.service.PaymentTarget;
import com.payment.payment.service.StartPayingCommand;
import com.payment.payment.service.StartPayingResult;

import java.time.Duration;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 승인 서킷 브레이커가 무엇을 실패로 세고, 언제 토스를 부르지 않는지 Facade 단위로 검증한다. (phase-05 5-5)
 * 실제 DB에서 우리 주문·재고가 어떻게 남는지는 {@code PaymentCircuitBreakerIntegrationTest}에서 본다.
 * <p>
 * 기준값: 창 10건, 최소 5건, 실패율 50%, 반열기 시험 3건, 열림 200ms에서 시작해 두 배(최대 1초)
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentFacadeCircuitBreakerTest {

    private static final long AMOUNT = 20_000L;
    private static final Duration OPEN_WAIT_INITIAL = Duration.ofMillis(200);

    @Mock
    PaymentStateService paymentStateService;

    @Mock
    PaymentClient paymentClient;

    private PgApproveCircuitBreaker circuit;
    private PaymentFacade facade;
    private long nextOrderId = 1;

    @BeforeEach
    void setUp() {
        circuit = PgApproveCircuitBreaker.of(10, 5, 50, 3, OPEN_WAIT_INITIAL, 2, Duration.ofSeconds(1));
        facade = new PaymentFacade(paymentStateService, paymentClient, circuit);
        given(paymentStateService.startPaying(any())).willAnswer(invocation -> {
            Long orderId = ((StartPayingCommand) invocation.getArgument(0)).orderId();
            return new StartPayingResult.Proceed(new PaymentTarget(orderId, "order-no-" + orderId, AMOUNT));
        });
        given(paymentStateService.complete(any(), any())).willReturn(new PaymentResponse(
                1L, 10L, "payment-key", AMOUNT, OrderStatus.PAID, PaymentStatus.APPROVED, null));
    }

    @Test
    @DisplayName("토스가 계속 결과 모름(재시도까지)이면 5건 뒤 서킷이 열리고, 6번째 요청은 결제 시작도 토스 호출도 없이 503 PAYMENT_GATEWAY_UNAVAILABLE로 거절된다 (결과 모름 기록 5건에서 늘지 않음)")
    void opensAfterUnknownsAndRejectsWithoutTouchingDbOrPg() {
        // given
        willThrow(new PaymentTimeoutException()).given(paymentClient).approve(any());
        approveTimes(5);

        // when
        Throwable rejected = catchApprove();

        // then
        assertThat(errorCode(rejected)).isEqualTo(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE);
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);
        verify(paymentStateService, times(5)).startPaying(any());
        verify(paymentClient, times(10)).approve(any()); // 5건 × (첫 호출 + 재시도)
        verify(paymentStateService, times(5)).markUnknown(any(), any(), any());
    }

    @Test
    @DisplayName("연결 실패는 토스가 응답하지 않은 것이라 실패로 센다: 연결 실패 5건이면 열린다")
    void connectionFailuresOpen() {
        // given
        willThrow(new PaymentGatewayException(PaymentGatewayException.CONNECTION_FAILED)).given(paymentClient).approve(any());

        // when
        for (int i = 0; i < 5; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_GATEWAY_ERROR);
        }

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);
        verify(paymentClient, times(5)).approve(any()); // 연결 실패는 재시도하지 않는다
        verify(paymentStateService, times(5)).fail(any(), eq(ErrorCode.PAYMENT_GATEWAY_ERROR), isNull());
        verify(paymentStateService, never()).markUnknown(any(), any(), any());

        // then: 6번째 요청은 결제 시작도 토스 호출도 없이 거절된다
        assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE);
        verify(paymentStateService, times(5)).startPaying(any());
        verify(paymentClient, times(5)).approve(any());
    }

    @Test
    @DisplayName("거절(4xx)과 키 오류는 토스가 응답한 것이라 성공으로 센다: 거절 5건 + 키 오류 5건이 와도 닫혀 있고 다음 요청은 토스로 간다")
    void declinesAndKeyErrorsDoNotOpen() {
        // given
        willThrow(new PaymentDeclinedException("한도 초과")).given(paymentClient).approve(any());
        approveTimes(5);
        willThrow(new PaymentGatewayException("UNAUTHORIZED_KEY")).given(paymentClient).approve(any());
        approveTimes(5);

        // when
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());
        approveSuccessTimes(1);

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(11)).approve(any());
        verify(paymentStateService, times(5)).fail(any(), eq(ErrorCode.PAYMENT_DECLINED), isNull());
        verify(paymentStateService, times(5)).fail(any(), eq(ErrorCode.PAYMENT_GATEWAY_ERROR), isNull());
        verify(paymentStateService, times(1)).complete(any(), any());
    }

    @Test
    @DisplayName("재시도와의 순서: 첫 호출 결과 모름 + 재시도 성공은 성공 1건이다. 결과 모름 2건 + 재시도 성공 3건이면 실패율 40%라 닫혀 있다 (재시도를 따로 세면 5/8=62%로 열린다)")
    void retrySuccessCountsAsOneSuccess() {
        // given
        willThrow(new PaymentTimeoutException()).given(paymentClient).approve(any());
        approveTimes(2);
        willThrow(new PaymentTimeoutException())
                .willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .willThrow(new PaymentTimeoutException())
                .willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .willThrow(new PaymentTimeoutException())
                .willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .given(paymentClient).approve(any());

        // when
        approveSuccessTimes(3);

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(10)).approve(any()); // 앞 2건 × 2 + 뒤 3건 × 2
        verify(paymentStateService, times(3)).complete(any(), any());
        verify(paymentStateService, times(2)).markUnknown(any(), isNull(), isNull());
    }

    @Test
    @DisplayName("열림 시간이 지나면 반열기로 시험 요청 3건을 토스에 보내고, 모두 성공하면 닫힌다")
    void halfOpenSuccessCloses() throws InterruptedException {
        // given
        openCircuit();
        Thread.sleep(OPEN_WAIT_INITIAL.toMillis() + 100);
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());

        // when
        approveSuccessTimes(3);

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(13)).approve(any()); // 열기 5건 × 2 + 시험 3건
    }

    @Test
    @DisplayName("반열기에서 토스를 부르지 않고 끝난 요청(재고 부족 3건)은 허가를 돌려줘서, 시험 허가가 사라지지 않고 다음 요청이 토스로 간다")
    void halfOpenRejectedBeforePgReleasesPermission() throws InterruptedException {
        // given
        openCircuit();
        Thread.sleep(OPEN_WAIT_INITIAL.toMillis() + 100);
        willReturn(new StartPayingResult.Rejected(ErrorCode.STOCK_NOT_AVAILABLE)).given(paymentStateService).startPaying(any());
        for (int i = 0; i < 3; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE);
        }
        willReturn(new StartPayingResult.Proceed(new PaymentTarget(99L, "order-no-99", AMOUNT)))
                .given(paymentStateService).startPaying(any());
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());

        // when
        approveSuccessTimes(3);

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(13)).approve(any()); // 열기 5건 × 2 + 시험 3건 (재고 부족 3건은 토스를 부르지 않음)
    }

    @Test
    @DisplayName("반열기 시험이 다시 실패하면 열림 시간이 두 배(200ms → 400ms)가 되고, 닫힌 뒤 다시 열리면 처음 값(200ms)으로 돌아간다")
    void openWaitGrowsAndResetsAfterClose() throws InterruptedException {
        // given: 열림(200ms) → 반열기 시험 3건 실패 → 다시 열림(400ms)
        openCircuit();
        Thread.sleep(OPEN_WAIT_INITIAL.toMillis() + 100);
        approveTimes(3);
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);

        // when // then: 300ms 뒤에는 아직 열림, 500ms 뒤에는 반열기
        Thread.sleep(300);
        assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE);
        Thread.sleep(200);
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());
        approveTimes(3);
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);

        // when // then: 다시 열리면 200ms 뒤에 반열기 (두 배가 이어지지 않음)
        openCircuit();
        Thread.sleep(OPEN_WAIT_INITIAL.toMillis() + 100);
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());
        approveTimes(1);
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
    }

    @Test
    @DisplayName("PG 승인 뒤 우리 DB 반영이 실패해도 서킷에는 성공으로 센다: 반영 실패 5건이 와도 닫혀 있다")
    void dbFailureAfterApproveIsNotCounted() {
        // given
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());
        willThrow(new IllegalStateException("DB 반영 실패")).given(paymentStateService).complete(any(), any());

        // when
        for (int i = 0; i < 5; i++) {
            assertThat(catchApprove()).isInstanceOf(IllegalStateException.class).hasMessage("DB 반영 실패");
        }

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentStateService, never()).fail(any(), any(), any());
        verify(paymentStateService, times(5)).complete(any(), any());
        // 보상 취소하지 않고 결과 모름(failure_code 없음, approved_amount 기록)으로 남긴다
        verify(paymentStateService, times(5)).markUnknown(any(), isNull(), eq(AMOUNT));
        verify(paymentClient, never()).cancel(any(), any(), any());
    }

    @Test
    @DisplayName("승인 금액 불일치로 보상 취소가 성공해도 서킷에는 실패로 세지 않는다: 불일치 5건 모두 PAYMENT_AMOUNT_MISMATCH 실패로 기록되고 서킷은 닫혀 있다")
    void compensationSuccessIsNotCounted() {
        // given: 토스가 서버 금액(20,000)과 다른 10,000으로 승인
        willReturn(PgApproveResult.done("pg-tx", 10_000L, PaymentMethod.CARD)).given(paymentClient).approve(any());

        // when
        for (int i = 0; i < 5; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_AMOUNT_MISMATCH);
        }

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(5)).approve(any());
        verify(paymentClient, times(5)).cancel(eq("pg-tx"), any(), any());
        verify(paymentStateService, times(5)).fail(any(), eq(ErrorCode.PAYMENT_AMOUNT_MISMATCH), eq(10_000L));
        verify(paymentStateService, never()).markUnknown(any(), any(), any());
        verify(paymentStateService, never()).complete(any(), any());
    }

    @Test
    @DisplayName("승인 금액 불일치 뒤 보상 취소가 재시도까지 결과 모름이어도 서킷에는 실패로 세지 않는다: 5건 모두 결과 모름(PAYMENT_CANCEL_FAILED)으로 기록되고 서킷은 닫혀 다음 요청이 토스로 간다")
    void compensationFailureIsNotCounted() {
        // given: 토스가 10,000으로 승인하고, 보상 취소는 계속 결과 모름(타임아웃·5xx)
        willReturn(PgApproveResult.done("pg-tx", 10_000L, PaymentMethod.CARD)).given(paymentClient).approve(any());
        willThrow(new PaymentTimeoutException()).given(paymentClient).cancel(any(), any(), any());

        // when
        for (int i = 0; i < 5; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_TIMEOUT);
        }

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(5)).approve(any());
        verify(paymentClient, times(10)).cancel(eq("pg-tx"), any(), any()); // 5건 × (첫 취소 + 재시도)
        verify(paymentStateService, times(5)).markUnknown(any(), eq(ErrorCode.PAYMENT_CANCEL_FAILED), eq(10_000L));
        verify(paymentStateService, never()).fail(any(), any(), any());

        // then: 다음 요청은 서킷에 막히지 않고 토스로 간다
        willReturn(PgApproveResult.done("pg-tx", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());
        approveSuccessTimes(1);
        verify(paymentClient, times(6)).approve(any());
    }

    @Test
    @DisplayName("최소 호출 수(5건)를 채우기 전에는 결과 모름 4건(재시도 포함 토스 호출 8번, 실패율 100%)이 와도 서킷이 닫혀 있고 5번째 요청이 토스로 간다")
    void staysClosedBelowMinimumCalls() {
        // given
        willThrow(new PaymentTimeoutException()).given(paymentClient).approve(any());

        // when
        for (int i = 0; i < 4; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_TIMEOUT);
        }

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(8)).approve(any());
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD)).given(paymentClient).approve(any());
        approveSuccessTimes(1);
        verify(paymentClient, times(9)).approve(any());
    }

    @Test
    @DisplayName("5건 중 결과 모름 2건 + 성공 3건이면 실패율 40%로 기준(50% 이상) 미만이라 서킷이 닫혀 있다")
    void staysClosedBelowFailureRate() {
        // given: 결과 모름 2건 = 토스 호출 4번(재시도 포함), 그 뒤는 성공
        willThrow(new PaymentTimeoutException())
                .willThrow(new PaymentTimeoutException())
                .willThrow(new PaymentTimeoutException())
                .willThrow(new PaymentTimeoutException())
                .willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .given(paymentClient).approve(any());

        // when
        for (int i = 0; i < 2; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_TIMEOUT);
        }
        approveSuccessTimes(3);

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(7)).approve(any()); // 2건 × 2 + 3건
        verify(paymentStateService, times(2)).markUnknown(any(), isNull(), isNull());
        verify(paymentStateService, times(3)).complete(any(), any());
    }

    @Test
    @DisplayName("5건 중 성공 2건 + 결과 모름 3건이면 실패율 60%로 기준(50% 이상)을 넘어 서킷이 열리고, 6번째 요청은 결제 시작도 토스 호출도 없이 PAYMENT_GATEWAY_UNAVAILABLE로 거절된다")
    void opensAtFailureRateAboveThreshold() {
        // given: 성공 2건 = 토스 호출 2번, 그 뒤는 결과 모름(건마다 재시도 포함 2번)
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .willThrow(new PaymentTimeoutException())
                .given(paymentClient).approve(any());
        approveSuccessTimes(2);

        // when
        for (int i = 0; i < 3; i++) {
            assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_TIMEOUT);
        }

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE);
        verify(paymentClient, times(8)).approve(any()); // 2건 + 3건 × 2, 6번째는 부르지 않음
        verify(paymentStateService, times(5)).startPaying(any());
    }

    @Test
    @DisplayName("반열기 시험 3건 중 결과 모름 1건 + 성공 2건이면 실패율 33%로 기준(50% 이상) 미만이라 서킷이 닫힌다")
    void halfOpenClosesWhenOneOfThreeFails() throws InterruptedException {
        // given: 열림 → 열림 시간 경과. 시험은 성공 → 성공 → 결과 모름(재시도 포함 토스 호출 2번)
        openCircuit();
        Thread.sleep(OPEN_WAIT_INITIAL.toMillis() + 100);
        willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .willReturn(PgApproveResult.done("payment-key", AMOUNT, PaymentMethod.CARD))
                .willThrow(new PaymentTimeoutException())
                .given(paymentClient).approve(any());

        // when
        approveSuccessTimes(2);
        assertThat(errorCode(catchApprove())).isEqualTo(ErrorCode.PAYMENT_TIMEOUT);

        // then
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(paymentClient, times(14)).approve(any()); // 열기 5건 × 2 + 시험 2건 + 1건 × 2
    }

    /** 결과 모름 5건으로 서킷을 연다. 이후 승인 호출은 결과 모름으로 둔다. */
    private void openCircuit() {
        willThrow(new PaymentTimeoutException()).given(paymentClient).approve(any());
        approveTimes(5);
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    /** 결과와 상관없이 n건 승인 요청을 보낸다. */
    private void approveTimes(int n) {
        for (int i = 0; i < n; i++) {
            catchApprove();
        }
    }

    /** 성공해야 하는 승인 n건을 보낸다. 예외로 끝나면 삼키지 않고 테스트를 실패시킨다. */
    private void approveSuccessTimes(int n) {
        for (int i = 0; i < n; i++) {
            assertThat(catchApprove()).as("성공해야 하는 승인 요청이 예외로 끝났다").isNull();
        }
    }

    private Throwable catchApprove() {
        long orderId = nextOrderId++;
        try {
            facade.approve(orderId, "key-" + orderId, AMOUNT, "payment-key-" + orderId, PaymentMethod.CARD);
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    private static ErrorCode errorCode(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).getErrorCode();
    }
}
