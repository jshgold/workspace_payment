package com.payment.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payment.common.exception.ErrorCode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** phase-05 5-4: 결제수단과 가상계좌 입금 대기 간선. (state-transitions.md Payment 전이표) */
class PaymentEntityTest {

    private Payment requested(PaymentMethod method) {
        return Payment.request(1L, "key-1", "payment-key-1", 20_000L, method);
    }

    @Test
    @DisplayName("결제 시도는 요청의 결제수단을 담아 REQUESTED로, PG 호출 전 거절은 FAILED로 생성된다")
    void storesMethod() {
        // when
        Payment card = requested(PaymentMethod.CARD);
        Payment rejected = Payment.rejected(1L, "key-2", "payment-key-2", 20_000L,
                PaymentMethod.VIRTUAL_ACCOUNT, ErrorCode.STOCK_NOT_AVAILABLE);

        // then
        assertThat(card.getMethod()).isEqualTo(PaymentMethod.CARD);
        assertThat(card.getStatus()).isEqualTo(PaymentStatus.REQUESTED);
        assertThat(rejected.getMethod()).isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(rejected.getStatus()).isEqualTo(PaymentStatus.FAILED);
    }

    @Test
    @DisplayName("결제수단이 없으면 시도 기록을 만들 수 없다")
    void methodIsRequired() {
        // when // then
        assertThatThrownBy(() -> Payment.request(1L, "key-1", "payment-key-1", 20_000L, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Payment.rejected(1L, "key-1", "payment-key-1", 20_000L, null,
                ErrorCode.STOCK_NOT_AVAILABLE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("가상계좌: REQUESTED → WAITING_FOR_DEPOSIT(승인 금액 없음) → APPROVED(입금 확정 때 승인 금액 기록)")
    void depositConfirmed() {
        // given
        Payment payment = requested(PaymentMethod.VIRTUAL_ACCOUNT);

        // when
        payment.markWaitingForDeposit();
        PaymentStatus waiting = payment.getStatus();
        Long approvedAmountWhileWaiting = payment.getApprovedAmount();
        payment.confirmDeposit(20_000L);

        // then
        assertThat(waiting).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(approvedAmountWhileWaiting).isNull();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payment.getApprovedAmount()).isEqualTo(20_000L);
    }

    @Test
    @DisplayName("가상계좌: 입금 기한이 지나면 WAITING_FOR_DEPOSIT → FAILED + VIRTUAL_ACCOUNT_EXPIRED")
    void depositExpired() {
        // given
        Payment payment = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        payment.markWaitingForDeposit();

        // when
        payment.expireDeposit();

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureCode()).isEqualTo(ErrorCode.VIRTUAL_ACCOUNT_EXPIRED.name());
    }

    @Test
    @DisplayName("카드 결제는 입금 대기가 될 수 없다 (승인 반영·대사 모두)")
    void cardCannotWaitForDeposit() {
        // given
        Payment card = requested(PaymentMethod.CARD);

        // when // then
        assertThatThrownBy(card::markWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(card::confirmWaitingForDepositByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThat(card.getStatus()).isEqualTo(PaymentStatus.REQUESTED);
    }

    @Test
    @DisplayName("REQUESTED가 아니면 입금 대기로, WAITING_FOR_DEPOSIT이 아니면 입금 확정·기한 만료로 바꿀 수 없다")
    void depositTransitionsRejectOtherStates() {
        // given
        Payment approved = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        approved.markWaitingForDeposit();
        approved.confirmDeposit(20_000L);
        Payment requested = requested(PaymentMethod.VIRTUAL_ACCOUNT);

        // when // then
        assertThatThrownBy(approved::markWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> approved.confirmDeposit(20_000L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(approved::expireDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> requested.confirmDeposit(20_000L)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(requested::expireDeposit).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("대사: REQUESTED·UNKNOWN 가상계좌 결제는 조회 결과로 WAITING_FOR_DEPOSIT이 되고 결과 모름 사유는 지워진다")
    void waitingForDepositByReconciliation() {
        // given
        Payment requested = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        Payment unknown = Payment.request(2L, "key-2", "payment-key-2", 20_000L, PaymentMethod.VIRTUAL_ACCOUNT);
        unknown.markUnknown(ErrorCode.PAYMENT_TIMEOUT, null);
        Payment waiting = Payment.request(3L, "key-3", "payment-key-3", 20_000L, PaymentMethod.VIRTUAL_ACCOUNT);
        waiting.markWaitingForDeposit();

        // when
        requested.confirmWaitingForDepositByReconciliation();
        unknown.confirmWaitingForDepositByReconciliation();

        // then
        assertThat(requested.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(unknown.getStatus()).isEqualTo(PaymentStatus.WAITING_FOR_DEPOSIT);
        assertThat(unknown.getFailureCode()).isNull();
        assertThatThrownBy(waiting::confirmWaitingForDepositByReconciliation).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("입금 대기는 승인 대사의 대상이 아니다 (결과 모름이 아니라 아직 결과가 없는 것)")
    void waitingForDepositIsNotAwaitingReconciliation() {
        // given
        Payment payment = requested(PaymentMethod.VIRTUAL_ACCOUNT);

        // when
        payment.markWaitingForDeposit();

        // then
        assertThat(payment.isAwaitingReconciliation()).isFalse();
    }

    @Test
    @DisplayName("토스 응답의 결제수단이 저장한 값과 다르면 응답으로 고치고 true를, 같거나 null이면 그대로 두고 false를 돌려준다")
    void correctMethod() {
        // given
        Payment differs = requested(PaymentMethod.CARD);
        Payment same = requested(PaymentMethod.CARD);
        Payment noValue = requested(PaymentMethod.CARD);

        // when
        boolean corrected = differs.correctMethod(PaymentMethod.VIRTUAL_ACCOUNT);
        boolean unchanged = same.correctMethod(PaymentMethod.CARD);
        boolean ignored = noValue.correctMethod(null);

        // then
        assertThat(corrected).isTrue();
        assertThat(differs.getMethod()).isEqualTo(PaymentMethod.VIRTUAL_ACCOUNT);
        assertThat(unchanged).isFalse();
        assertThat(same.getMethod()).isEqualTo(PaymentMethod.CARD);
        assertThat(ignored).isFalse();
        assertThat(noValue.getMethod()).isEqualTo(PaymentMethod.CARD);
    }

    @Test
    @DisplayName("결과가 확정된 결제(APPROVED)의 결제수단은 바꿀 수 없다")
    void correctMethodAfterResultIsRejected() {
        // given
        Payment payment = requested(PaymentMethod.CARD);
        payment.approve(20_000L);

        // when // then
        assertThatThrownBy(() -> payment.correctMethod(PaymentMethod.VIRTUAL_ACCOUNT))
                .isInstanceOf(IllegalStateException.class);
        assertThat(payment.getMethod()).isEqualTo(PaymentMethod.CARD);
    }

    @Test
    @DisplayName("입금 전 취소: WAITING_FOR_DEPOSIT → CANCELED. 카드와 같은 cancel()로 확정한다 (5-4 결정 8)")
    void cancelBeforeDeposit() {
        // given
        Payment payment = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        payment.markWaitingForDeposit();

        // when
        payment.cancel();

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    @DisplayName("APPROVED·WAITING_FOR_DEPOSIT이 아닌 결제(REQUESTED, FAILED, CANCELED)는 취소 확정할 수 없다")
    void cancelRejectsOtherStates() {
        // given
        Payment requested = requested(PaymentMethod.CARD);
        Payment expired = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        expired.markWaitingForDeposit();
        expired.expireDeposit();
        Payment canceled = requested(PaymentMethod.CARD);
        canceled.approve(20_000L);
        canceled.cancel();

        // when // then
        assertThatThrownBy(requested::cancel).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(expired::cancel).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceled::cancel).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("취소가 무산되면 돌아갈 곳은 Payment 상태로 정한다: WAITING_FOR_DEPOSIT이면 입금 대기, APPROVED면 결제 완료, 그 밖의 상태는 예외")
    void returnStatusWhenCancelFails() {
        // given
        Payment waiting = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        waiting.markWaitingForDeposit();
        Payment approved = requested(PaymentMethod.CARD);
        approved.approve(20_000L);
        Payment requested = requested(PaymentMethod.CARD);

        // when // then
        assertThat(waiting.returnsToWaitingForDepositWhenCancelFails()).isTrue();
        assertThat(approved.returnsToWaitingForDepositWhenCancelFails()).isFalse();
        assertThatThrownBy(requested::returnsToWaitingForDepositWhenCancelFails).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("취소에 환불 계좌가 필요한 것은 입금된 가상계좌(VIRTUAL_ACCOUNT + APPROVED)뿐이다. 카드 APPROVED, 가상계좌 WAITING_FOR_DEPOSIT은 필요 없다 (5-4 결정 10)")
    void requiresRefundAccountOnlyAfterDeposit() {
        // given
        Payment deposited = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        deposited.markWaitingForDeposit();
        deposited.confirmDeposit(20_000L);
        Payment waiting = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        waiting.markWaitingForDeposit();
        Payment card = requested(PaymentMethod.CARD);
        card.approve(20_000L);

        // when // then
        assertThat(deposited.requiresRefundAccountToCancel()).isTrue();
        assertThat(waiting.requiresRefundAccountToCancel()).isFalse();
        assertThat(card.requiresRefundAccountToCancel()).isFalse();
    }

    @Test
    @DisplayName("환불 계좌는 계좌번호가 '-' 없는 숫자 20자 이하, 은행 코드·예금주 필수이고, 문자열로 찍을 때 계좌번호 끝 4자리 외에는 가린다")
    void refundReceiveAccount() {
        // given
        RefundReceiveAccount account = new RefundReceiveAccount("088", "12345678901234", "홍길동");

        // when // then
        assertThat(account.toString()).doesNotContain("12345678901234").doesNotContain("홍길동").contains("****1234");
        assertThatThrownBy(() -> new RefundReceiveAccount("088", "123-456", "홍길동")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundReceiveAccount("088", "1".repeat(21), "홍길동")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundReceiveAccount(" ", "1234", "홍길동")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundReceiveAccount("088", "1234", " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("취소 무산 시 돌아갈 곳은 취소가 진행될 수 있는 Payment(WAITING_FOR_DEPOSIT, APPROVED)만 답한다. UNKNOWN·FAILED·CANCELED(카드·가상계좌 모두)는 예외")
    void returnStatusWhenCancelFailsRejectsOtherStates() {
        // given
        Payment unknown = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        unknown.markUnknown(ErrorCode.PAYMENT_TIMEOUT, null);
        Payment declined = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        declined.fail(ErrorCode.PAYMENT_DECLINED, null);
        Payment expired = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        expired.markWaitingForDeposit();
        expired.expireDeposit();
        Payment canceledBeforeDeposit = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        canceledBeforeDeposit.markWaitingForDeposit();
        canceledBeforeDeposit.cancel();
        Payment canceledCard = requested(PaymentMethod.CARD);
        canceledCard.approve(20_000L);
        canceledCard.cancel();

        // when // then
        assertThatThrownBy(unknown::returnsToWaitingForDepositWhenCancelFails).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(declined::returnsToWaitingForDepositWhenCancelFails).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(expired::returnsToWaitingForDepositWhenCancelFails).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceledBeforeDeposit::returnsToWaitingForDepositWhenCancelFails)
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceledCard::returnsToWaitingForDepositWhenCancelFails).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("가상계좌라도 입금되지 않은 Payment(REQUESTED, FAILED, CANCELED)는 취소에 환불 계좌가 필요 없다. 필요한 것은 APPROVED뿐")
    void virtualAccountNotApprovedDoesNotRequireRefundAccount() {
        // given
        Payment requested = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        Payment expired = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        expired.markWaitingForDeposit();
        expired.expireDeposit();
        Payment declined = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        declined.fail(ErrorCode.PAYMENT_DECLINED, null);
        Payment canceledAfterDeposit = requested(PaymentMethod.VIRTUAL_ACCOUNT);
        canceledAfterDeposit.markWaitingForDeposit();
        canceledAfterDeposit.confirmDeposit(20_000L);
        canceledAfterDeposit.cancel();

        // when // then
        assertThat(requested.requiresRefundAccountToCancel()).isFalse();
        assertThat(expired.requiresRefundAccountToCancel()).isFalse();
        assertThat(declined.requiresRefundAccountToCancel()).isFalse();
        assertThat(canceledAfterDeposit.requiresRefundAccountToCancel())
                .as("입금 후 취소가 끝난 결제는 다시 취소하지 않으므로 계좌가 필요 없다").isFalse();
    }

    @Test
    @DisplayName("환불 계좌번호는 숫자만 허용한다: 영문이 섞이거나 빈 문자열·null이면 거절하고, 숫자 정확히 20자는 허용한다")
    void refundAccountNumberBoundary() {
        // when
        RefundReceiveAccount twenty = new RefundReceiveAccount("088", "1".repeat(20), "홍길동");

        // then
        assertThat(twenty.accountNumber()).hasSize(20);
        assertThatThrownBy(() -> new RefundReceiveAccount("088", "1234abcd5678", "홍길동"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundReceiveAccount("088", "", "홍길동"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RefundReceiveAccount("088", null, "홍길동"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
