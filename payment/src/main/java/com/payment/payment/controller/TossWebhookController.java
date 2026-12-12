package com.payment.payment.controller;

import com.payment.payment.dto.DepositCallbackRequest;
import com.payment.payment.service.VirtualAccountWebhookService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 토스 웹훅 수신. 토스 개발자센터에는 {@code DEPOSIT_CALLBACK} 하나만 등록한다. (결정 6, F9)
 * 10초 안에 200을 주지 않으면 토스가 다시 보낸다(F4). 그래서 secret 불일치·대상 없음도 200이다(5-4 5단계 ①②).
 * 200이 아닌 응답은 본문 형식 오류(400)와 우리 DB 장애(5xx)뿐이고, 둘 다 재전송으로 다시 받는다.
 * 서명 헤더({@code tosspayments-webhook-signature})는 검증하지 않는다. (결정 9, 알려진 한계)
 */
@RestController
@RequestMapping("/api/webhooks/toss")
@RequiredArgsConstructor
public class TossWebhookController {

    private final VirtualAccountWebhookService webhookService;

    @PostMapping("/deposit-callback")
    public ResponseEntity<Void> depositCallback(@Valid @RequestBody DepositCallbackRequest request) {
        webhookService.requestDepositCheck(request);
        return ResponseEntity.ok().build();
    }
}
