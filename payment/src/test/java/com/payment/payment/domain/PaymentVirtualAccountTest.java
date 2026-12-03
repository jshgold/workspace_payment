package com.payment.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentVirtualAccountTest {

    private static final LocalDateTime DUE = LocalDateTime.of(2026, 12, 4, 14, 0);

    @Test
    @DisplayName("승인 응답으로 발급하면 은행·계좌번호·입금 기한·secret을 담고, 확인 요청·입금 확인 시각은 비어 있다")
    void issueWithSecret() {
        // when
        PaymentVirtualAccount account = PaymentVirtualAccount.issue(1L, "20", "X6505636518308", DUE, "secret-1");

        // then
        assertThat(account.getPaymentId()).isEqualTo(1L);
        assertThat(account.getBankCode()).isEqualTo("20");
        assertThat(account.getAccountNumber()).isEqualTo("X6505636518308");
        assertThat(account.getDueDate()).isEqualTo(DUE);
        assertThat(account.getSecret()).isEqualTo("secret-1");
        assertThat(account.getCheckRequestedAt()).isNull();
        assertThat(account.getDepositSeenAt()).isNull();
    }

    @Test
    @DisplayName("대사 조회로 들어온 계좌는 secret 없이(NULL) 발급할 수 있다")
    void issueWithoutSecret() {
        // when
        PaymentVirtualAccount account = PaymentVirtualAccount.issue(1L, "20", "X6505636518308", DUE, null);

        // then
        assertThat(account.getSecret()).isNull();
    }

    @Test
    @DisplayName("결제 ID·은행 코드·계좌번호·입금 기한이 없거나 길이를 넘으면, secret이 공백이거나 길이를 넘으면 발급할 수 없다")
    void issueValidation() {
        // when // then
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(null, "20", "123", DUE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, " ", "123", DUE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, "2".repeat(11), "123", DUE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, "20", null, DUE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, "20", "1".repeat(51), DUE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, "20", "123", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, "20", "123", DUE, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentVirtualAccount.issue(1L, "20", "123", DUE, "s".repeat(101)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
