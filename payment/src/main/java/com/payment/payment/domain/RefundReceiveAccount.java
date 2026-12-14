package com.payment.payment.domain;

/**
 * 입금 후 가상계좌 취소에서 환불받을 고객 계좌. 토스 취소 API의 {@code refundReceiveAccount}로 넘기기만 하고 DB에 저장하지 않는다. (5-4 결정 10)
 * <p>
 * 계좌번호·예금주는 개인정보라 로그에 남지 않도록 {@link #toString()}에서 가린다.
 *
 * @param bankCode      토스 은행 코드
 * @param accountNumber {@code -} 없는 숫자, 20자 이하
 * @param holderName    예금주, 60자 이하
 */
public record RefundReceiveAccount(String bankCode, String accountNumber, String holderName) {

    public static final int ACCOUNT_NUMBER_MAX_LENGTH = 20;
    public static final int HOLDER_NAME_MAX_LENGTH = 60;

    public RefundReceiveAccount {
        if (bankCode == null || bankCode.isBlank()) {
            throw new IllegalArgumentException("환불 계좌 은행 코드는 필수입니다.");
        }
        if (accountNumber == null || !accountNumber.matches("\\d{1," + ACCOUNT_NUMBER_MAX_LENGTH + "}")) {
            throw new IllegalArgumentException("환불 계좌번호는 '-' 없는 숫자 20자 이하여야 합니다.");
        }
        if (holderName == null || holderName.isBlank() || holderName.length() > HOLDER_NAME_MAX_LENGTH) {
            throw new IllegalArgumentException("환불 계좌 예금주는 60자 이하로 필수입니다.");
        }
    }

    @Override
    public String toString() {
        String tail = accountNumber.length() <= 4 ? accountNumber : accountNumber.substring(accountNumber.length() - 4);
        return "RefundReceiveAccount[bankCode=" + bankCode + ", accountNumber=****" + tail + ", holderName=***]";
    }
}
