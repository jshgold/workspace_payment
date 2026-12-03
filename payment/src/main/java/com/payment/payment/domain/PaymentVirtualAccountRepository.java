package com.payment.payment.domain;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentVirtualAccountRepository extends JpaRepository<PaymentVirtualAccount, Long> {

    Optional<PaymentVirtualAccount> findByPaymentId(Long paymentId);
}
