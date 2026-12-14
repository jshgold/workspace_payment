package com.payment.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payment.common.exception.ErrorCode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** phase-05 5-4: 결제수단과 가상계좌 입금 대기 간선. (intent.md Payment 전이표) */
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
}
