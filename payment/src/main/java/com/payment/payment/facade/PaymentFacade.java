package com.payment.payment.facade;

import com.payment.common.exception.BusinessException;
import com.payment.common.exception.ErrorCode;
import com.payment.payment.domain.PaymentClient;
import com.payment.payment.domain.PaymentDeclinedException;
import com.payment.payment.domain.PaymentGatewayException;
import com.payment.payment.domain.PaymentMethod;
import com.payment.payment.domain.PgApproveRequest;
import com.payment.payment.domain.PgApproveResult;
import com.payment.payment.dto.PaymentResponse;
import com.payment.payment.service.PaymentStateService;
import com.payment.payment.service.PaymentTarget;
import com.payment.payment.service.StartPayingCommand;
import com.payment.payment.service.StartPayingResult;

import java.time.Duration;
import java.util.UUID;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 결제 승인 오케스트레이션. 이 클래스에는 {@code @Transactional}이 없다. (ARCHITECTURE 5-2: 선 외부 I/O → 후 DB 트랜잭션)
 * <pre>
 * 1. startPaying (짧은 트랜잭션) 멱등키 재전송 확인 + 주문 선점 + 재고 차감 + 시도 기록(Payment REQUESTED)
 *                               PG 호출 전 거절(재고 부족, 요청 금액 불일치)이면 실패를 기록하고 여기서 끝난다
 * 2. PG 승인 호출 (트랜잭션 밖)   DB 커넥션을 쥐지 않는다
 * 3. 결과 반영    (짧은 트랜잭션) 아래 셋 중 하나
 * </pre>
 * PG 결과는 "돈이 나갔는지 아는가"로 셋으로 나눈다. 이 분류를 섞지 않는다.
 * <ul>
 *   <li>성공: {@code complete} → PAID / APPROVED</li>
 *   <li>성공(가상계좌 발급): {@code issueVirtualAccount} → WAITING_FOR_DEPOSIT / WAITING_FOR_DEPOSIT + 계좌 기록, 재고 유지 (5-4)</li>
 *   <li>명확한 실패 (거절, 요청이 PG에 닿지 않은 연동 오류): {@code fail} → FAILED / FAILED, 재고 복구</li>
 *   <li>결과 모름 (타임아웃, 5xx, 알 수 없는 예외): {@code markUnknown} → PAYMENT_UNKNOWN / UNKNOWN, 재고 유지 (대사의 몫)</li>
 * </ul>
 * PG 승인 금액이 서버 금액과 다르면 PG 승인을 취소(보상)한다. 취소가 성공해야 FAILED로 확정하고,
 * 취소도 실패하면 돈이 묶였는지 모르므로 결과 모름으로 둔다.
 * <p>
 * 서버 금액 그대로 승인됐는데 반영(DB)만 실패하면 보상 취소하지 않는다. 고객이 동의했고 돈도 나간 정상 결제이므로
 * 결과 모름으로 남기고 대사가 PAID로 확정한다. (decisions.md "승인 후 DB 반영 실패", 2026-11-26)
 * <p>
 * 요청 1건의 트랜잭션은 2번이다. (트러블슈팅 개선 B, 재설계 전 4번)
 * <p>
 * PG 승인·보상 취소가 결과 모름이면 같은 PG 멱등키로 1번 다시 묻는다({@link PgRetry}). 승인 키는 주문번호로 만들고
 * ({@link PgApproveRequest#idempotencyKey()}), 보상 취소 키는 시도 기록이 없으므로 호출마다 새로 만든다. (phase-04 4-5)
 * <p>
 * 승인 서킷 브레이커({@link PgApproveCircuitBreaker})는 토스 호출을 감싸지 않는다. 허가는 1번(결제 시작) 앞에서 받고,
 * 결과는 2번(PG 승인 호출) 직후에 알린다. 토스 호출만 감싸면 1번이 커밋된 뒤 서킷 거절이 나와, 아래 "알 수 없는 예외"로
 * 분류돼 우리 주문이 PAYMENT_UNKNOWN이 된다. 3번(우리 DB 반영) 실패와 보상 취소는 서킷에 세지 않는다. (phase-05 5-5)
 */
@Slf4j
@Service
public class PaymentFacade {

    private final PaymentStateService paymentStateService;
    private final PaymentClient paymentClient;
    private final Duration pgRetryDelay;
    private final PgApproveCircuitBreaker approveCircuit;

    @Autowired
    public PaymentFacade(PaymentStateService paymentStateService, PaymentClient paymentClient,
                         @Value("${app.pg.retry-delay:200ms}") Duration pgRetryDelay,
                         PgApproveCircuitBreaker approveCircuit) {
        this.paymentStateService = paymentStateService;
        this.paymentClient = paymentClient;
        this.pgRetryDelay = pgRetryDelay;
        this.approveCircuit = approveCircuit;
    }

    /** 테스트에서 직접 만들 때 쓴다. 재시도 전에 기다리지 않고, 서킷 브레이커는 끈다(항상 허가). */
    public PaymentFacade(PaymentStateService paymentStateService, PaymentClient paymentClient) {
        this(paymentStateService, paymentClient, PgApproveCircuitBreaker.disabled());
    }

    /** 서킷 브레이커 테스트에서 직접 만들 때 쓴다. 재시도 전에 기다리지 않는다. */
    public PaymentFacade(PaymentStateService paymentStateService, PaymentClient paymentClient,
                         PgApproveCircuitBreaker approveCircuit) {
        this(paymentStateService, paymentClient, Duration.ZERO, approveCircuit);
    }

    public PaymentResponse approve(Long orderId, String idempotencyKey, long requestedAmount, String paymentKey,
                                   PaymentMethod method) {
        // 형식이 틀린 요청은 시도로 기록할 수 없으므로(필수 값 없음) 트랜잭션 전에 거절한다.
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("멱등키는 필수입니다.");
        }
        if (paymentKey == null || paymentKey.isBlank()) {
            throw new IllegalArgumentException("결제 키는 필수입니다.");
        }
        if (method == null) {
            throw new IllegalArgumentException("결제수단은 필수입니다.");
        }

        // 서킷이 열려 있으면 결제 시작 트랜잭션 전에 거절한다. 토스를 부르지 않았으니 시도로 기록하지 않는다.
        // 우리 주문은 PENDING, 재고는 그대로라 같은 주문·같은 키로 다시 누르면 처음부터 진행된다. (5-5)
        if (!approveCircuit.tryAcquirePermission()) {
            log.warn("승인 서킷이 열려 있어 토스를 부르지 않고 거절한다. orderId={}, state={}", orderId, approveCircuit.state());
            throw new BusinessException(ErrorCode.PAYMENT_GATEWAY_UNAVAILABLE);
        }

        // [측정 전용] 구간별 소요 시간 기록. 흐름에는 영향이 없다. (PaymentSegmentTimer)
        PaymentSegmentTimer.start(orderId);
        String result = "FAIL";
        try {
            StartPayingResult started = startPaying(
                    new StartPayingCommand(orderId, idempotencyKey, requestedAmount, paymentKey, method));

            PaymentResponse response = switch (started) {
                case StartPayingResult.Replayed replayed -> {
                    result = "REPLAY";
                    yield replayed.response();
                }
                case StartPayingResult.Rejected rejected -> throw new BusinessException(rejected.errorCode());
                case StartPayingResult.Proceed proceed -> approveWithPg(proceed.target(), paymentKey);
            };
            if (!"REPLAY".equals(result)) {
                result = "OK";
            }
            return response;
        } finally {
            PaymentSegmentTimer.finish(result);
        }
    }

    /**
     * 결제 시작이 토스를 부르지 않고 끝나면(재전송 응답, PG 호출 전 거절, 예외) 받은 서킷 허가를 돌려준다.
     * 돌려주지 않으면 반열기의 시험 허가가 결과 없이 사라져 서킷이 반열기에 갇힌다.
     */
    private StartPayingResult startPaying(StartPayingCommand command) {
        StartPayingResult started;
        try {
            started = PaymentSegmentTimer.time("startPaying", () -> paymentStateService.startPaying(command));
        } catch (RuntimeException e) {
            approveCircuit.releasePermission();
            throw e;
        }
        if (!(started instanceof StartPayingResult.Proceed)) {
            approveCircuit.releasePermission();
        }
        return started;
    }

    private PaymentResponse approveWithPg(PaymentTarget target, String paymentKey) {
        PgApproveResult approveResult = requestApproval(target, paymentKey);

        // 가상계좌도 금액이 다르면 같은 보상 취소를 한다. 입금 전이라 발급된 계좌가 취소되고 FAILED + 재고 복구가 된다.
        if (approveResult.approvedAmount() != target.amount()) {
            log.error("PG 승인 금액 불일치. orderId={}, 서버 금액={}, 승인 금액={}",
                    target.orderId(), target.amount(), approveResult.approvedAmount());
            compensate(target.orderId(), approveResult, ErrorCode.PAYMENT_AMOUNT_MISMATCH, "승인 금액 불일치");
            throw new BusinessException(ErrorCode.PAYMENT_AMOUNT_MISMATCH);
        }

        if (approveResult.isWaitingForDeposit()) {
            return issueVirtualAccount(target.orderId(), approveResult);
        }
        return complete(target.orderId(), approveResult);
    }

    /**
     * 서킷에는 재시도까지 끝난 최종 결과를 1번 알린다. 토스가 응답했으면(승인, 거절, 키 오류) 성공,
     * 응답하지 않았으면(결과 모름, 연결 실패) 실패로 센다. 거절을 실패로 세면 카드 거절이 몰릴 때 멀쩡한 토스를 막는다. (5-5)
     */
    private PgApproveResult requestApproval(PaymentTarget target, String paymentKey) {
        long startedAt = System.nanoTime();
        try {
            PgApproveRequest request = new PgApproveRequest(target.orderNo(), paymentKey, target.amount());
            PgApproveResult approveResult = PaymentSegmentTimer.time("pgApprove", () -> PgRetry.onceOnUnknown(
                    pgRetryDelay, "승인", target.orderId(), () -> paymentClient.approve(request)));
            approveCircuit.recordResponded(System.nanoTime() - startedAt);
            return approveResult;
        } catch (PaymentDeclinedException e) {
            approveCircuit.recordResponded(System.nanoTime() - startedAt);
            recordFailure(target.orderId(), ErrorCode.PAYMENT_DECLINED, null);
            throw e;
        } catch (PaymentGatewayException e) {
            // 요청이 PG에 닿지 않았음이 확실한 연동 오류(연결 실패, 인증 오류 등). 돈이 나가지 않았다.
            if (e.isConnectionFailure()) {
                approveCircuit.recordNoResponse(System.nanoTime() - startedAt, e);
            } else {
                approveCircuit.recordResponded(System.nanoTime() - startedAt);
            }
            recordFailure(target.orderId(), ErrorCode.PAYMENT_GATEWAY_ERROR, null);
            throw e;
        } catch (RuntimeException e) {
            // 타임아웃·5xx·알 수 없는 예외는 승인 여부를 모른다. 실패로 확정하면 승인된 결제를 놓칠 수 있다.
            approveCircuit.recordNoResponse(System.nanoTime() - startedAt, e);
            recordUnknown(target.orderId(), null, null, e);
            throw e;
        }
    }

    private PaymentResponse complete(Long orderId, PgApproveResult approveResult) {
        try {
            return PaymentSegmentTimer.time("complete", () -> paymentStateService.complete(orderId, approveResult));
        } catch (RuntimeException e) {
            // 돈은 서버 금액 그대로 나갔고 실패한 것은 우리 기록뿐이다. 되돌리지 않고 대사가 PAID로 확정한다.
            log.error("PG 승인 후 결제 반영 실패. 보상 취소하지 않고 결과 모름으로 남겨 대사에 맡긴다. orderId={}, pgTransactionId={}",
                    orderId, approveResult.pgTransactionId(), e);
            recordUnknown(orderId, null, approveResult.approvedAmount(), e);
            throw e;
        }
    }

    /**
     * 가상계좌 발급을 반영한다. 반영(DB)만 실패하면 complete와 같이 되돌리지 않고 결과 모름으로 남긴다.
     * 승인 대사가 조회로 WAITING_FOR_DEPOSIT을 확인해 확정한다(4단계, 이때 {@code secret}은 NULL).
     * {@code approved_amount}는 남기지 않는다. 가상계좌에서 이 값은 입금이 확정될 때 채우기 때문이다.
     */
    private PaymentResponse issueVirtualAccount(Long orderId, PgApproveResult approveResult) {
        try {
            return PaymentSegmentTimer.time("issueVirtualAccount",
                    () -> paymentStateService.issueVirtualAccount(orderId, approveResult));
        } catch (RuntimeException e) {
            log.error("PG 가상계좌 발급 후 반영 실패. 결과 모름으로 남겨 대사에 맡긴다. orderId={}, pgTransactionId={}",
                    orderId, approveResult.pgTransactionId(), e);
            recordUnknown(orderId, null, null, e);
            throw e;
        }
    }

    /**
     * PG 승인을 취소하고, 취소가 성공한 경우에만 실패로 확정한다(재고 복구 포함).
     * 취소가 실패하면 돈이 묶였는지 모르므로 결과 모름(PAYMENT_UNKNOWN + PAYMENT_CANCEL_FAILED)으로 남겨 대사 대상으로 만든다.
     */
    private void compensate(Long orderId, PgApproveResult approveResult, ErrorCode failureCode, String reason) {
        try {
            // 보상 취소는 시도 기록이 없으므로 호출마다 키를 새로 만든다. 이 호출 안의 재시도만 같은 키를 쓴다.
            String pgIdempotencyKey = UUID.randomUUID().toString();
            PaymentSegmentTimer.time("pgCancel", () -> PgRetry.onceOnUnknown(pgRetryDelay, "보상 취소", orderId,
                    () -> paymentClient.cancel(approveResult.pgTransactionId(), reason, pgIdempotencyKey)));
        } catch (RuntimeException e) {
            log.error("보상 취소 실패. 돈이 묶여 있을 수 있어 결과 모름으로 남긴다. orderId={}, pgTransactionId={}",
                    orderId, approveResult.pgTransactionId(), e);
            recordUnknown(orderId, ErrorCode.PAYMENT_CANCEL_FAILED, approveResult.approvedAmount(), e);
            throw e;
        }
        recordFailure(orderId, failureCode, approveResult.approvedAmount());
    }

    /**
     * 실패 기록 자체가 실패해도 호출자가 던질 원래 예외를 가리지 않는다. (로그로 남긴다)
     * 이때 주문은 PAYING으로 남고, 오래된 PAYING은 대사가 확정한다. (4-4)
     */
    private void recordFailure(Long orderId, ErrorCode failureCode, Long approvedAmount) {
        try {
            PaymentSegmentTimer.time("fail", () -> paymentStateService.fail(orderId, failureCode, approvedAmount));
        } catch (RuntimeException e) {
            log.error("결제 실패 기록에 실패했다. PAYING으로 남아 대사가 필요하다. orderId={}, failureCode={}",
                    orderId, failureCode, e);
        }
    }

    private void recordUnknown(Long orderId, ErrorCode reason, Long approvedAmount, RuntimeException cause) {
        try {
            PaymentSegmentTimer.time("unknown", () -> paymentStateService.markUnknown(orderId, reason, approvedAmount));
        } catch (RuntimeException e) {
            log.error("결제 결과 모름 기록에 실패했다. PAYING으로 남아 대사가 필요하다. orderId={}, cause={}",
                    orderId, cause.getClass().getSimpleName(), e);
        }
    }
}
