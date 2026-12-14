package com.payment.payment.dto;

import com.payment.payment.domain.RefundReceiveAccount;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * @param refundReceiveAccount 환불받을 계좌. 가상계좌 결제가 입금 완료({@code PAID})된 주문을 취소할 때만 필수이고,
 *                             그 밖의 취소(카드, 입금 전 취소)에서는 보내도 쓰지 않는다. (5-4 결정 10)
 */
public record CancelPaymentRequest(
        @NotBlank(message = "취소 사유는 필수입니다.")
        @Size(max = 200, message = "취소 사유는 200자 이하여야 합니다.")
        String reason,

        @Valid
        RefundAccount refundReceiveAccount
) {

    public CancelPaymentRequest(String reason) {
        this(reason, null);
    }

    public RefundReceiveAccount toRefundReceiveAccount() {
        return refundReceiveAccount == null ? null : refundReceiveAccount.toDomain();
    }

    public record RefundAccount(
            @NotBlank(message = "환불 계좌 은행 코드는 필수입니다.")
            String bankCode,

            @NotBlank(message = "환불 계좌번호는 필수입니다.")
            @Pattern(regexp = "\\d{1,20}", message = "환불 계좌번호는 '-' 없는 숫자 20자 이하여야 합니다.")
            String accountNumber,

            @NotBlank(message = "환불 계좌 예금주는 필수입니다.")
            @Size(max = RefundReceiveAccount.HOLDER_NAME_MAX_LENGTH, message = "환불 계좌 예금주는 60자 이하여야 합니다.")
            String holderName
    ) {

        RefundReceiveAccount toDomain() {
            return new RefundReceiveAccount(bankCode, accountNumber, holderName);
        }

        @Override
        public String toString() {
            return "RefundAccount[masked]";
        }
    }
}
