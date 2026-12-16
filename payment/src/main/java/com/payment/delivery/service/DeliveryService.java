package com.payment.delivery.service;

import com.payment.delivery.domain.Delivery;
import com.payment.delivery.domain.DeliveryRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 배송 접수. (phase-06 6-2)
 * 같은 결제 완료 메시지가 다시 오면 먼저 조회해 건너뛴다(앞단). 같은 주문 메시지는 같은 파티션으로 가고
 * 그룹 안에서 소비자 하나가 차례로 읽으므로, 중복은 "처리한 뒤에 하나 더" 온다. 동시에 둘이 오지 않으므로 조회로 막힌다.
 * 이 전제가 깨지면 {@code UNIQUE(order_id)}가 막는다. (decisions.md "배송 중복 처리")
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeliveryService {

    private final DeliveryRepository deliveryRepository;

    /** @return 새로 접수했으면 true, 이미 접수된 주문이면 false */
    @Transactional
    public boolean accept(Long orderId) {
        if (deliveryRepository.existsByOrderId(orderId)) {
            log.info("[배송] 이미 접수된 주문이다. 같은 결제 완료 메시지를 다시 받았다. orderId={}", orderId);
            return false;
        }
        deliveryRepository.saveAndFlush(Delivery.ready(orderId));
        return true;
    }

    @Transactional(readOnly = true)
    public boolean isAccepted(Long orderId) {
        return deliveryRepository.existsByOrderId(orderId);
    }
}
