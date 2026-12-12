package com.payment.payment.service;

import java.time.LocalDateTime;
import java.util.Optional;

import com.payment.payment.domain.PaymentVirtualAccount;
import com.payment.payment.domain.PaymentVirtualAccountRepository;
import com.payment.payment.dto.DepositCallbackRequest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 가상계좌 입금 웹훅({@code DEPOSIT_CALLBACK})을 "다시 확인해 달라"는 신호로만 기록한다. (phase-05 5-4 결정 5 A', 결정 6)
 * <ul>
 *   <li>주문 상태를 바꾸지 않고 토스를 조회하지도 않는다. 조회와 전이는 입금 대사 회차가 한다.</li>
 *   <li>주문 상태와 본문 {@code status}를 보지 않는다. 은행 입금 취소 웹훅은 이미 {@code PAID}인 주문에도 온다.</li>
 *   <li>{@code secret} 불일치, 대상 없음(없는 주문, 카드 결제, 계좌 발급 전)은 찍지 않고 {@code log.warn}만 남긴다.
 *       호출부는 이때도 200을 준다. 다시 받아도 결과가 같아 토스 재전송(F4)은 소음만 늘린다.</li>
 *   <li>같은 웹훅이 다시 오면 확인 요청 시각을 새 시각으로 덮어쓴다. 수신 기록 테이블은 없다.</li>
 *   <li>주문 행을 잠그지 않는다. 계좌 행 한 컬럼만 바꾸므로 잠금 순서({@code orders} → 상품)와 엮이지 않는다.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VirtualAccountWebhookService {

    private final PaymentVirtualAccountRepository virtualAccountRepository;

    /** @return 확인 요청을 찍었으면 true. 찍지 않은 경우도 웹훅 응답은 200이다. */
    @Transactional
    public boolean requestDepositCheck(DepositCallbackRequest request) {
        Optional<PaymentVirtualAccount> found = virtualAccountRepository.findByOrderNo(request.orderId());
        if (found.isEmpty()) {
            log.warn("입금 웹훅 대상 계좌가 없다. 찍지 않는다. (없는 주문·카드 결제·계좌 발급 전) orderNo={}, status={}, transactionKey={}",
                    request.orderId(), request.status(), request.transactionKey());
            return false;
        }

        PaymentVirtualAccount account = found.get();
        if (!account.acceptsWebhookSecret(request.secret())) {
            log.warn("입금 웹훅 secret이 저장값과 다르다. 찍지 않는다. orderNo={}, status={}, transactionKey={}",
                    request.orderId(), request.status(), request.transactionKey());
            return false;
        }

        LocalDateTime requestedAt = LocalDateTime.now();
        virtualAccountRepository.markCheckRequested(account.getId(), requestedAt);
        log.info("입금 웹훅 확인 요청 기록. orderNo={}, status={}, transactionKey={}, secretChecked={}, checkRequestedAt={}",
                request.orderId(), request.status(), request.transactionKey(), account.getSecret() != null, requestedAt);
        return true;
    }
}
