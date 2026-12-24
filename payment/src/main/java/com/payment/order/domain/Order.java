package com.payment.order.domain;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.payment.common.util.UuidV7;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductStatus;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(name = "orders", uniqueConstraints = {
        @UniqueConstraint(name = "uk_orders_order_no", columnNames = {"order_no"})
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Order {

    public static final int ORDER_NO_LENGTH = 36;

    /** 한 주문에 담을 수 있는 최대 상품 수 (intent.md 2절) */
    public static final int MAX_ITEMS = 20;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 외부 노출용 주문번호(UUIDv7). PG에 보내는 orderId이기도 하다.
     * 내부 PK(순차 정수)를 PG나 API로 내보내면 주문 건수가 추측되므로 별도 값을 둔다. 한 번 정해지면 바꾸지 않는다.
     */
    @Column(name = "order_no", nullable = false, updatable = false, length = ORDER_NO_LENGTH)
    private String orderNo;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    /** 주문 항목. 주문과 함께 저장되고(PERSIST) 지워지지 않는다. 바깥에는 읽기 전용으로 내보낸다. */
    @OneToMany(mappedBy = "order", cascade = CascadeType.PERSIST)
    private List<OrderItem> items = new ArrayList<>();

    /** 서버가 계산한 결제 예정 금액 = Σ(항목 단가 × 수량). 클라이언트 값은 받지 않는다. (PG 승인 금액과 비교) */
    @Column(name = "total_price", nullable = false)
    private long totalPrice;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OrderStatus status;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Builder(access = AccessLevel.PRIVATE)
    private Order(String orderNo, Long memberId, OrderStatus status) {
        this.orderNo = orderNo;
        this.memberId = memberId;
        this.status = status;
    }

    /**
     * 주문을 생성한다. 재고는 차감하지 않고 "주문 가능 여부"만 락 없이 확인한다. (화면 편의)
     * 실제 차감은 결제 시작에서 비관적 락으로 보장한다. 여기서 읽은 재고는 곧 낡을 수 있다.
     * <p>
     * 모든 항목을 검사한 뒤, 주문할 수 없는 상품이 하나라도 있으면 그 상품을 <b>모두</b> 담아 거절한다.
     * 첫 상품에서 끊으면 고객이 하나를 빼고 다시 주문했다가 다음 상품에서 또 거절당한다. (intent.md 5절)
     *
     * @throws IllegalArgumentException 항목이 없음, {@value #MAX_ITEMS}개 초과, 같은 상품 중복, 수량 0 이하
     * @throws StockShortageException   품절·판매중지·삭제된 상품이나 재고가 모자란 상품이 있음
     */
    public static Order create(Long memberId, List<OrderLine> lines) {
        validateLines(memberId, lines);

        List<StockShortage> shortages = lines.stream()
                .map(Order::shortageOf)
                .filter(Objects::nonNull)
                .toList();
        if (!shortages.isEmpty()) {
            throw new StockShortageException(shortages);
        }

        Order order = Order.builder()
                .orderNo(UuidV7.generate().toString())
                .memberId(memberId)
                .status(OrderStatus.PENDING)
                .build();
        for (OrderLine line : lines) {
            Product product = line.product();
            order.items.add(OrderItem.create(order, product.getId(), line.quantity(), product.getPrice()));
        }
        order.totalPrice = order.items.stream()
                .mapToLong(OrderItem::amount)
                .reduce(0L, Math::addExact);
        return order;
    }

    /** 읽기 전용 항목 목록. 항목 추가·삭제는 {@link #create}에서만 한다. */
    public List<OrderItem> getItems() {
        return Collections.unmodifiableList(items);
    }

    private static void validateLines(Long memberId, List<OrderLine> lines) {
        if (memberId == null) {
            throw new IllegalArgumentException("회원 ID는 필수입니다.");
        }
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("주문 항목은 1개 이상이어야 합니다.");
        }
        if (lines.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("주문 항목은 최대 " + MAX_ITEMS + "개입니다. 요청: " + lines.size());
        }
        Set<Long> productIds = new HashSet<>();
        for (OrderLine line : lines) {
            if (line == null || line.product() == null) {
                throw new IllegalArgumentException("상품은 필수입니다.");
            }
            if (line.quantity() <= 0) {
                throw new IllegalArgumentException("주문 수량은 0보다 커야 합니다.");
            }
            if (!productIds.add(line.product().getId())) {
                throw new IllegalArgumentException("같은 상품을 한 주문에 두 번 담을 수 없습니다. 상품 ID: " + line.product().getId());
            }
        }
    }

    /** 주문할 수 없으면 사유를 담은 값, 주문할 수 있으면 null */
    private static StockShortage shortageOf(OrderLine line) {
        Product product = line.product();
        if (product.isDeleted() || product.getStatus() != ProductStatus.ON_SALE) {
            return new StockShortage(product.getId(), line.quantity(), product.getStock(), StockShortageReason.NOT_ON_SALE);
        }
        if (product.getStock() < line.quantity()) {
            return new StockShortage(product.getId(), line.quantity(), product.getStock(), StockShortageReason.OUT_OF_STOCK);
        }
        return null;
    }

    /**
     * PG 승인 호출 전에 주문을 선점한다. PENDING일 때만 가능하다.
     * 동시에 들어온 두 번째 요청은 호출하는 쪽의 락 때문에 이 시점에 이미 PAYING을 보고 거절된다.
     */
    public void startPaying() {
        assertStatus(OrderStatus.PENDING, "결제를 시작할 수 없는 주문 상태입니다.");
        this.status = OrderStatus.PAYING;
    }

    /** PG 승인 결과를 반영해 결제 완료로 바꾼다. PAYING일 때만 가능하다. */
    public void markPaid() {
        assertStatus(OrderStatus.PAYING, "결제 완료 처리할 수 없는 주문 상태입니다.");
        this.status = OrderStatus.PAID;
    }

    /**
     * PG를 호출하기 전에 결제 시도를 거절하고 주문을 끝낸다. (재고 부족, 요청 금액 불일치)
     * 다시 결제하려면 새 주문을 만든다. 결제 시도 이전 상태로 되돌리는 간선은 없다.
     */
    public void rejectBeforePaying() {
        assertStatus(OrderStatus.PENDING, "결제 시작을 거절할 수 없는 주문 상태입니다.");
        this.status = OrderStatus.FAILED;
    }

    /** 돈이 나가지 않은 것이 확정된 실패(PG 거절, 보상 취소 완료)로 주문을 끝낸다. 재고 복구는 호출하는 쪽이 같은 트랜잭션에서 한다. */
    public void markFailed() {
        assertStatus(OrderStatus.PAYING, "결제 실패 처리할 수 없는 주문 상태입니다.");
        this.status = OrderStatus.FAILED;
    }

    /** PG 응답을 놓쳐 승인 여부를 모른다. 재고를 쥔 채 대사를 기다린다. */
    public void markPaymentUnknown() {
        assertStatus(OrderStatus.PAYING, "결제 결과 모름으로 바꿀 수 없는 주문 상태입니다.");
        this.status = OrderStatus.PAYMENT_UNKNOWN;
    }

    /** 가상계좌가 발급돼 고객 입금을 기다린다. {@code PAYING → WAITING_FOR_DEPOSIT}. 재고는 쥔 채로 둔다. (5-4) */
    public void markWaitingForDeposit() {
        assertStatus(OrderStatus.PAYING, "입금 대기로 바꿀 수 없는 주문 상태입니다.");
        this.status = OrderStatus.WAITING_FOR_DEPOSIT;
    }

    /** 입금 대사: 입금 확정 대기를 지나도 입금이 그대로다. {@code WAITING_FOR_DEPOSIT → PAID}. 재고는 건드리지 않는다. (5-4) */
    public void confirmDeposit() {
        assertStatus(OrderStatus.WAITING_FOR_DEPOSIT, "입금 확정할 수 없는 주문 상태입니다.");
        this.status = OrderStatus.PAID;
    }

    /** 입금 대사: 입금 기한이 지났다. {@code WAITING_FOR_DEPOSIT → FAILED}. 재고 복구는 호출하는 쪽이 같은 트랜잭션에서 한다. (5-4) */
    public void expireDeposit() {
        assertStatus(OrderStatus.WAITING_FOR_DEPOSIT, "입금 기한 만료로 바꿀 수 없는 주문 상태입니다.");
        this.status = OrderStatus.FAILED;
    }

    /**
     * PG 취소 호출 전에 주문을 선점한다. {@code PAID → CANCELING}, {@code WAITING_FOR_DEPOSIT → CANCELING}(입금 전 취소, 5-4).
     * 무산되면 어디로 돌아갈지는 주문이 기억하지 않고 Payment 상태로 정한다. (state-transitions.md 1절)
     */
    public void startCanceling() {
        if (this.status != OrderStatus.PAID && this.status != OrderStatus.WAITING_FOR_DEPOSIT) {
            throw new IllegalStateException("결제 취소를 시작할 수 없는 주문 상태입니다. 현재 상태: " + this.status);
        }
        this.status = OrderStatus.CANCELING;
    }

    /** PG 취소 결과를 반영해 취소 완료로 바꾼다. CANCELING일 때만 가능하다. 전 항목도 함께 CANCELED가 된다. */
    public void markCanceled() {
        assertStatus(OrderStatus.CANCELING, "취소 완료 처리할 수 없는 주문 상태입니다.");
        cancelAllItems();
    }

    /** PG 취소 응답을 놓쳐 취소 여부를 모른다. 재고는 복구하지 않고 대사를 기다린다. */
    public void markCancelUnknown() {
        assertStatus(OrderStatus.CANCELING, "취소 결과 모름으로 바꿀 수 없는 주문 상태입니다.");
        this.status = OrderStatus.CANCEL_UNKNOWN;
    }

    /**
     * PG가 취소를 명확히 거절해 결제가 그대로 살아 있을 때 선점을 풀어 재시도를 허용한다.
     * 상태 전이표의 예외 간선이다. 확정된 결과를 지우는 것이 아니라 진행 중인 취소 시도가 무산된 것이다.
     */
    public void revertToPaid() {
        assertStatus(OrderStatus.CANCELING, "결제 완료로 되돌릴 수 없는 주문 상태입니다.");
        this.status = OrderStatus.PAID;
    }

    /**
     * 입금 전 취소를 PG가 명확히 거절했다. {@code CANCELING → WAITING_FOR_DEPOSIT}. (5-4)
     * {@link #revertToPaid()}와 같은 예외 간선이다. 호출하는 쪽이 Payment가 {@code WAITING_FOR_DEPOSIT}일 때 고른다.
     */
    public void revertToWaitingForDeposit() {
        assertStatus(OrderStatus.CANCELING, "입금 대기로 되돌릴 수 없는 주문 상태입니다.");
        this.status = OrderStatus.WAITING_FOR_DEPOSIT;
    }

    /** 결제를 시작하지 않은 채 버려진 주문을 만료한다. 재고를 쥐고 있지 않으므로 재고는 건드리지 않는다. (4-4) */
    public void expire() {
        assertStatus(OrderStatus.PENDING, "만료할 수 없는 주문 상태입니다.");
        this.status = OrderStatus.EXPIRED;
    }

    /** 승인 대사의 대상인지. 결과 모름이거나, 응답이 기록되지 못한 채 남은 진행 중 상태 */
    public boolean isAwaitingPaymentReconciliation() {
        return this.status == OrderStatus.PAYING || this.status == OrderStatus.PAYMENT_UNKNOWN;
    }

    /** 취소 대사의 대상인지 */
    public boolean isAwaitingCancelReconciliation() {
        return this.status == OrderStatus.CANCELING || this.status == OrderStatus.CANCEL_UNKNOWN;
    }

    /** 대사: PG 조회로 승인이 확인됐다. {@code PAYING | PAYMENT_UNKNOWN → PAID} (4-4) */
    public void confirmPaidByReconciliation() {
        assertAwaitingPaymentReconciliation();
        this.status = OrderStatus.PAID;
    }

    /** 대사: PG 조회로 가상계좌 발급이 확인됐다. {@code PAYING | PAYMENT_UNKNOWN → WAITING_FOR_DEPOSIT}. 재고는 쥔 채로 둔다. (5-4) */
    public void confirmWaitingForDepositByReconciliation() {
        assertAwaitingPaymentReconciliation();
        this.status = OrderStatus.WAITING_FOR_DEPOSIT;
    }

    /** 대사: PG 조회로 돈이 나가지 않았음(또는 돌려줬음)이 확인됐다. {@code PAYING | PAYMENT_UNKNOWN → FAILED}. 재고 복구는 호출하는 쪽이 같은 트랜잭션에서 한다. */
    public void confirmFailedByReconciliation() {
        assertAwaitingPaymentReconciliation();
        this.status = OrderStatus.FAILED;
    }

    /** 대사: 보상 재취소마저 실패해 돈이 묶였는지 모른다. {@code PAYING → PAYMENT_UNKNOWN}. 이미 결과 모름이면 그대로 둔다. */
    public void keepPaymentUnknownByReconciliation() {
        assertAwaitingPaymentReconciliation();
        this.status = OrderStatus.PAYMENT_UNKNOWN;
    }

    /** 대사: PG 조회로 취소가 확인됐다. {@code CANCELING | CANCEL_UNKNOWN → CANCELED}. 전 항목도 함께 CANCELED가 된다. 재고 복구는 호출하는 쪽이 한다. */
    public void confirmCanceledByReconciliation() {
        assertAwaitingCancelReconciliation();
        cancelAllItems();
    }

    /**
     * 대사: PG 조회로 취소되지 않았음이 확인됐다. {@code CANCELING | CANCEL_UNKNOWN → PAID}.
     * 전이표의 예외 간선이다. 취소 시도가 무산된 것이고, 시도는 기록으로 남는다.
     */
    public void confirmCancelNotAppliedByReconciliation() {
        assertAwaitingCancelReconciliation();
        this.status = OrderStatus.PAID;
    }

    /**
     * 대사: 입금 전 취소가 되지 않았음이 확인됐다. {@code CANCELING | CANCEL_UNKNOWN → WAITING_FOR_DEPOSIT}. (5-4)
     * 호출하는 쪽이 Payment가 {@code WAITING_FOR_DEPOSIT}일 때 고른다. 재고는 쥔 채로 둔다.
     */
    public void confirmCancelNotAppliedBeforeDepositByReconciliation() {
        assertAwaitingCancelReconciliation();
        this.status = OrderStatus.WAITING_FOR_DEPOSIT;
    }

    /**
     * 대사: PG 조회가 NOT_FOUND_PAYMENT다. 결과가 아니라 장애이므로 대사 대상에서 빼고 사람이 확인한다.
     * {@code CANCELING | CANCEL_UNKNOWN → CANCEL_REVIEW}. 재고·결제는 그대로. (4-4)
     */
    public void markCancelReviewByReconciliation() {
        assertAwaitingCancelReconciliation();
        this.status = OrderStatus.CANCEL_REVIEW;
    }

    /** 사람이 원인을 고친 뒤 다시 대사하게 한다. {@code CANCEL_REVIEW → CANCEL_UNKNOWN}. 확정은 대사의 PG 조회로만 한다. (4-4) */
    public void reopenCancelReview() {
        assertStatus(OrderStatus.CANCEL_REVIEW, "취소 확인 필요 상태가 아닌 주문은 되돌릴 수 없습니다.");
        this.status = OrderStatus.CANCEL_UNKNOWN;
    }

    /**
     * 주문 {@code → CANCELED}와 전 항목 {@code NOT_CANCELED → CANCELED}를 함께 바꾼다.
     * 부분 취소가 없는 동안 "주문이 CANCELED면 모든 항목이 CANCELED"가 이것으로 성립한다. (state-transitions.md 4절)
     */
    private void cancelAllItems() {
        this.status = OrderStatus.CANCELED;
        items.forEach(OrderItem::cancel);
    }

    private void assertAwaitingPaymentReconciliation() {
        if (!isAwaitingPaymentReconciliation()) {
            throw new IllegalStateException("승인 대사로 확정할 수 없는 주문 상태입니다. 현재 상태: " + this.status);
        }
    }

    private void assertAwaitingCancelReconciliation() {
        if (!isAwaitingCancelReconciliation()) {
            throw new IllegalStateException("취소 대사로 확정할 수 없는 주문 상태입니다. 현재 상태: " + this.status);
        }
    }

    private void assertStatus(OrderStatus expected, String message) {
        if (this.status != expected) {
            throw new IllegalStateException(message + " 현재 상태: " + this.status);
        }
    }
}
