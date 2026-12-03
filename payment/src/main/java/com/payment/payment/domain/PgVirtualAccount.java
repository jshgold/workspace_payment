package com.payment.payment.domain;

import java.time.LocalDateTime;

/**
 * PG가 발급한 가상계좌 정보. 토스 Payment 객체의 {@code virtualAccount}와 최상위 {@code secret}에서 읽는다. (phase-05 5-4)
 *
 * @param bankCode      은행 두 자리 코드
 * @param accountNumber 발급된 계좌번호 (토스 최대 20자)
 * @param dueDate       입금 기한 (Asia/Seoul 시각). 만료 판정은 이 값을 기준으로 한다. (결정 4)
 * @param secret        웹훅 진위 확인 값. 승인 응답에만 있고 결제 조회에서는 null이다. (부록 F3)
 */
public record PgVirtualAccount(String bankCode, String accountNumber, LocalDateTime dueDate, String secret) {

    public PgVirtualAccount {
        if (bankCode == null || bankCode.isBlank()) {
            throw new IllegalArgumentException("가상계좌 은행 코드는 필수입니다.");
        }
        if (accountNumber == null || accountNumber.isBlank()) {
            throw new IllegalArgumentException("가상계좌 계좌번호는 필수입니다.");
        }
        if (dueDate == null) {
            throw new IllegalArgumentException("가상계좌 입금 기한은 필수입니다.");
        }
    }
}
