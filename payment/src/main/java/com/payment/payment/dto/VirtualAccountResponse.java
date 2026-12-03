package com.payment.payment.dto;

import java.time.LocalDateTime;

import com.payment.payment.domain.PaymentVirtualAccount;

/**
 * 고객이 입금할 가상계좌. 웹훅 진위 확인 값({@code secret})은 서버만 알아야 하므로 담지 않는다. (phase-05 5-4)
 *
 * @param dueDate 입금 기한 (Asia/Seoul 시각)
 */
public record VirtualAccountResponse(String bankCode, String accountNumber, LocalDateTime dueDate) {

    public static VirtualAccountResponse from(PaymentVirtualAccount virtualAccount) {
        return new VirtualAccountResponse(
                virtualAccount.getBankCode(), virtualAccount.getAccountNumber(), virtualAccount.getDueDate());
    }
}
