package com.payment.payment.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * 가상계좌 결제에 발급된 계좌. Payment와 1:1이다. (phase-05 5-4, 결정 1)
 * <ul>
 *   <li>Payment가 {@code WAITING_FOR_DEPOSIT}이 되는 트랜잭션(승인 응답 반영, 또는 응답을 놓친 뒤 대사 조회)에서 만든다.
 *       계좌번호는 토스 응답이 와야 알기 때문에 결제 시작 때는 만들지 않는다.</li>
 *   <li>계좌가 발급된 순간에만 행을 만들므로 은행·계좌번호·입금 기한에 NOT NULL을 건다.
 *       ({@code payment}에 두면 카드 행 때문에 걸 수 없다)</li>
 *   <li>{@code secret}은 토스 승인 응답에만 있다. NULL이면 "승인 응답을 놓쳐 모름"이다. (결정 9)</li>
 * </ul>
 */
@Entity
@Table(name = "payment_virtual_account", uniqueConstraints = {
        @UniqueConstraint(name = "uk_payment_virtual_account_payment_id", columnNames = {"payment_id"})
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentVirtualAccount {

    public static final int BANK_CODE_MAX_LENGTH = 10;
    public static final int ACCOUNT_NUMBER_MAX_LENGTH = 50;
    public static final int SECRET_MAX_LENGTH = 100;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false)
    private Long paymentId;

    @Column(name = "bank_code", nullable = false, length = BANK_CODE_MAX_LENGTH)
    private String bankCode;

    @Column(name = "account_number", nullable = false, length = ACCOUNT_NUMBER_MAX_LENGTH)
    private String accountNumber;

    /** 입금 기한. 만료 판정은 서버 설정이 아니라 이 값을 기준으로 한다. (결정 4) */
    @Column(name = "due_date", nullable = false)
    private LocalDateTime dueDate;

    /** 웹훅 진위 확인 값. 토스 승인 응답에만 있다. NULL = 승인 응답을 놓쳐 대사 조회로 들어온 주문. */
    @Column(name = "secret", length = SECRET_MAX_LENGTH)
    private String secret;

    /** 웹훅이 "다시 확인해 달라"고 요청한 시각. 입금 대사가 읽은 값과 같을 때만 지운다. (결정 5) */
    @Column(name = "check_requested_at")
    private LocalDateTime checkRequestedAt;

    /** 입금 대사 조회에서 DONE을 처음 본 시각. 입금 확정 대기에 쓴다. (결정 5) */
    @Column(name = "deposit_seen_at")
    private LocalDateTime depositSeenAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Builder(access = AccessLevel.PRIVATE)
    private PaymentVirtualAccount(Long paymentId, String bankCode, String accountNumber, LocalDateTime dueDate,
                                  String secret) {
        this.paymentId = paymentId;
        this.bankCode = bankCode;
        this.accountNumber = accountNumber;
        this.dueDate = dueDate;
        this.secret = secret;
    }

    /**
     * 발급된 계좌를 기록한다.
     *
     * @param secret 승인 응답의 {@code secret}. 대사 조회로 들어왔으면 null
     */
    public static PaymentVirtualAccount issue(Long paymentId, String bankCode, String accountNumber,
                                              LocalDateTime dueDate, String secret) {
        if (paymentId == null) {
            throw new IllegalArgumentException("결제 ID는 필수입니다.");
        }
        requireText(bankCode, BANK_CODE_MAX_LENGTH, "은행 코드");
        requireText(accountNumber, ACCOUNT_NUMBER_MAX_LENGTH, "계좌번호");
        if (dueDate == null) {
            throw new IllegalArgumentException("입금 기한은 필수입니다.");
        }
        if (secret != null) {
            requireText(secret, SECRET_MAX_LENGTH, "secret");
        }
        return PaymentVirtualAccount.builder()
                .paymentId(paymentId)
                .bankCode(bankCode)
                .accountNumber(accountNumber)
                .dueDate(dueDate)
                .secret(secret)
                .build();
    }

    /**
     * 입금 확인 중인지. 웹훅이 확인을 요청했거나 입금 대사가 {@code DONE}을 봤다. 이때 입금 전 취소는 409로 거절한다. (5-4 결정 8)
     */
    public boolean isDepositBeingChecked() {
        return checkRequestedAt != null || depositSeenAt != null;
    }

    /**
     * 웹훅 본문의 {@code secret}이 승인 응답으로 받은 값과 같은지 본다. (F2)
     * 저장된 값이 없으면(승인 응답을 놓친 주문) 비교할 수 없으므로 통과시킨다.
     * 위조 웹훅이 통과해도 확인 요청만 찍히고 상태는 대사 조회 결과로만 바뀐다. (결정 9)
     */
    public boolean acceptsWebhookSecret(String webhookSecret) {
        if (secret == null) {
            return true;
        }
        if (webhookSecret == null) {
            return false;
        }
        return MessageDigest.isEqual(
                secret.getBytes(StandardCharsets.UTF_8), webhookSecret.getBytes(StandardCharsets.UTF_8));
    }

    private static void requireText(String value, int maxLength, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "은(는) 필수입니다.");
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + "은(는) " + maxLength + "자 이하여야 합니다.");
        }
    }
}
