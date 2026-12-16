package com.payment.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.stream.IntStream;

import com.payment.common.exception.ErrorCode;
import com.payment.product.domain.Product;
import com.payment.product.domain.ProductStatus;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class OrderTest {

    private Product product(int stock) {
        return product(7L, 10_000, stock);
    }

    private Product product(long id, long price, int stock) {
        Product product = Product.create("상품" + id, price, stock);
        ReflectionTestUtils.setField(product, "id", id);
        return product;
    }

    private Order pendingOrder() {
        return Order.create(1L, List.of(new OrderLine(product(5), 1)));
    }

    @Test
    @DisplayName("판매중이고 재고가 충분한 상품 2개(1만원×3, 3천원×2)를 주문하면 PENDING 주문과 NOT_CANCELED 항목 2개가 만들어지고, 금액은 단가×수량의 합 3만6천원이다")
    void createWithMultipleItems() {
        // given
        Product keyboard = product(7L, 10_000, 5);
        Product mouse = product(8L, 3_000, 5);

        // when
        Order order = Order.create(1L, List.of(new OrderLine(keyboard, 3), new OrderLine(mouse, 2)));

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(order.getTotalPrice()).isEqualTo(36_000L);
        assertThat(order.getItems())
                .extracting(OrderItem::getProductId, OrderItem::getQuantity, OrderItem::getUnitPrice,
                        OrderItem::getCancelStatus, OrderItem::getOrder)
                .containsExactly(
                        tuple(7L, 3, 10_000L, OrderItemCancelStatus.NOT_CANCELED, order),
                        tuple(8L, 2, 3_000L, OrderItemCancelStatus.NOT_CANCELED, order));
    }

    @Test
    @DisplayName("주문을 만들어도 상품 재고는 차감되지 않는다")
    void createDoesNotDeductStock() {
        // given
        Product keyboard = product(7L, 10_000, 5);
        Product mouse = product(8L, 3_000, 2);

        // when
        Order.create(1L, List.of(new OrderLine(keyboard, 5), new OrderLine(mouse, 2)));

        // then
        assertThat(keyboard.getStock()).isEqualTo(5);
        assertThat(mouse.getStock()).isEqualTo(2);
    }

    @Test
    @DisplayName("항목 단가는 주문 생성 시점의 상품 가격이라, 생성 후 상품 가격이 바뀌어도 단가와 주문 금액은 그대로다")
    void unitPriceIsFixedAtCreation() {
        // given
        Product keyboard = product(7L, 10_000, 5);
        Order order = Order.create(1L, List.of(new OrderLine(keyboard, 2)));

        // when
        keyboard.update("키보드", 15_000, 5);

        // then
        assertThat(order.getItems().getFirst().getUnitPrice()).isEqualTo(10_000L);
        assertThat(order.getTotalPrice()).isEqualTo(20_000L);
    }

    @Test
    @DisplayName("상품 4개 중 재고 부족(재고 2에 3개)·품절·판매중지 3개가 섞이면 첫 상품에서 끊지 않고 3개를 모두 담아 STOCK_NOT_AVAILABLE로 거절한다")
    void createCollectsAllShortages() {
        // given
        Product enough = product(7L, 10_000, 5);
        Product shortStock = product(8L, 3_000, 2);
        Product soldOut = product(9L, 5_000, 0);
        Product stopped = product(10L, 5_000, 5);
        stopped.changeStatus(ProductStatus.STOPPED);
        List<OrderLine> lines = List.of(
                new OrderLine(enough, 1),
                new OrderLine(shortStock, 3),
                new OrderLine(soldOut, 1),
                new OrderLine(stopped, 2));

        // when // then
        assertThatThrownBy(() -> Order.create(1L, lines))
                .isInstanceOfSatisfying(StockShortageException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.STOCK_NOT_AVAILABLE);
                    assertThat(e.getShortages()).containsExactly(
                            new StockShortage(8L, 3, 2, StockShortageReason.OUT_OF_STOCK),
                            new StockShortage(9L, 1, 0, StockShortageReason.NOT_ON_SALE),
                            new StockShortage(10L, 2, 5, StockShortageReason.NOT_ON_SALE));
                });
    }

    @Test
    @DisplayName("소프트 삭제된 상품은 재고가 있어도 NOT_ON_SALE로 품절 목록에 담긴다")
    void deletedProductIsNotOnSale() {
        // given
        Product deleted = product(7L, 10_000, 5);
        deleted.delete();

        // when // then
        assertThatThrownBy(() -> Order.create(1L, List.of(new OrderLine(deleted, 1))))
                .isInstanceOfSatisfying(StockShortageException.class, e -> assertThat(e.getShortages())
                        .containsExactly(new StockShortage(7L, 1, 5, StockShortageReason.NOT_ON_SALE)));
    }

    @Test
    @DisplayName("재고와 주문 수량이 같으면 주문할 수 있다 (경계값)")
    void createWhenQuantityEqualsStock() {
        // given
        Product product = product(3);

        // when
        Order order = Order.create(1L, List.of(new OrderLine(product, 3)));

        // then
        assertThat(order.getTotalPrice()).isEqualTo(30_000L);
    }

    @Test
    @DisplayName("회원 ID 없음, 항목 없음(빈 목록·null), 수량 0, 수량 음수, 상품 없음은 Order.create가 각각의 사유 메시지로 IllegalArgumentException을 던진다 (OrderLine 생성은 검증하지 않는다)")
    void createFailsWithInvalidArguments() {
        // given: OrderLine을 람다 밖에서 만든다. 여기서 예외가 나면 Order.create의 검증이 아니다.
        Product product = product(5);
        List<OrderLine> validLines = List.of(new OrderLine(product, 1));
        List<OrderLine> zeroQuantity = List.of(new OrderLine(product, 0));
        List<OrderLine> negativeQuantity = List.of(new OrderLine(product, -1));
        List<OrderLine> nullProduct = List.of(new OrderLine(null, 1));

        // when // then
        assertThatThrownBy(() -> Order.create(null, validLines))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("회원 ID는 필수");
        assertThatThrownBy(() -> Order.create(1L, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1개 이상");
        assertThatThrownBy(() -> Order.create(1L, (List<OrderLine>) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1개 이상");
        assertThatThrownBy(() -> Order.create(1L, zeroQuantity))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("수량은 0보다 커야");
        assertThatThrownBy(() -> Order.create(1L, negativeQuantity))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("수량은 0보다 커야");
        assertThatThrownBy(() -> Order.create(1L, nullProduct))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("상품은 필수");
    }

    @Test
    @DisplayName("같은 상품을 한 주문에 두 번 담으면 재고가 충분해도 IllegalArgumentException이다")
    void createFailsWithDuplicateProduct() {
        // given
        Product product = product(7L, 10_000, 10);

        // when // then
        assertThatThrownBy(() -> Order.create(1L, List.of(new OrderLine(product, 1), new OrderLine(product, 2))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("두 번");
    }

    @Test
    @DisplayName("id가 같은(7) 상품을 서로 다른 Product 인스턴스로 두 번 담아도 같은 상품으로 보고 \"두 번\" 메시지의 IllegalArgumentException으로 거절한다")
    void createFailsWithDuplicateProductIdOfDifferentInstances() {
        // given
        Product first = product(7L, 10_000, 10);
        Product second = product(7L, 10_000, 10);
        List<OrderLine> lines = List.of(new OrderLine(first, 1), new OrderLine(second, 2));

        // when // then
        assertThat(first).isNotSameAs(second);
        assertThatThrownBy(() -> Order.create(1L, lines))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("두 번")
                .hasMessageContaining("7");
    }

    @Test
    @DisplayName("항목은 최대 20개까지 담을 수 있고, 21개면 IllegalArgumentException이다")
    void createFailsWhenTooManyItems() {
        // given
        List<OrderLine> twenty = lines(20);
        List<OrderLine> twentyOne = lines(21);

        // when
        Order order = Order.create(1L, twenty);

        // then
        assertThat(order.getItems()).hasSize(20);
        assertThatThrownBy(() -> Order.create(1L, twentyOne))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("최대 20개");
    }

    @Test
    @DisplayName("항목 검증(중복)은 재고 확인보다 먼저라, 중복과 품절이 함께 있으면 품절 목록이 아니라 IllegalArgumentException이다")
    void argumentValidationComesBeforeShortage() {
        // given
        Product soldOut = product(7L, 10_000, 0);

        // when // then
        assertThatThrownBy(() -> Order.create(1L, List.of(new OrderLine(soldOut, 1), new OrderLine(soldOut, 1))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("항목 목록은 읽기 전용이라 바깥에서 추가할 수 없다")
    void itemsAreUnmodifiable() {
        // given
        Order order = pendingOrder();

        // when // then
        assertThatThrownBy(() -> order.getItems().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private List<OrderLine> lines(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> new OrderLine(product(i, 1_000, 5), 1))
                .toList();
    }

    @Test
    @DisplayName("PENDING 주문은 결제를 시작하면 PAYING이 되고, PAYING이 PAID로 바뀐다")
    void paymentTransitions() {
        // given
        Order order = pendingOrder();

        // when
        order.startPaying();
        OrderStatus afterStart = order.getStatus();
        order.markPaid();

        // then
        assertThat(afterStart).isEqualTo(OrderStatus.PAYING);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("이미 PAYING이거나 PAID인 주문은 결제를 다시 시작할 수 없다")
    void startPayingFailsWhenNotPending() {
        // given
        Order paying = pendingOrder();
        paying.startPaying();
        Order paid = pendingOrder();
        paid.startPaying();
        paid.markPaid();

        // when // then
        assertThatThrownBy(paying::startPaying).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::startPaying).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PAYING이 아닌 주문은 결제 완료·실패·결과 모름으로 바꿀 수 없다")
    void payingTransitionsFailWhenNotPaying() {
        // given
        Order pending = pendingOrder();

        // when // then
        assertThatThrownBy(pending::markPaid).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(pending::markFailed).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(pending::markPaymentUnknown).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PAID 주문은 취소를 시작하면 CANCELING이 되고, CANCELING이 CANCELED로 바뀐다")
    void cancelTransitions() {
        // given
        Order order = paidOrder();

        // when
        order.startCanceling();
        OrderStatus afterStart = order.getStatus();
        order.markCanceled();

        // then
        assertThat(afterStart).isEqualTo(OrderStatus.CANCELING);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELED);
    }

    @Test
    @DisplayName("PAID가 아닌 주문(PENDING, CANCELING, CANCELED)은 취소를 시작할 수 없다")
    void startCancelingFailsWhenNotPaid() {
        // given
        Order pending = pendingOrder();
        Order canceling = paidOrder();
        canceling.startCanceling();
        Order canceled = paidOrder();
        canceled.startCanceling();
        canceled.markCanceled();

        // when // then
        assertThatThrownBy(pending::startCanceling).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceling::startCanceling).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceled::startCanceling).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("CANCELING이 아닌 주문은 취소 완료 처리하거나 PAID로 되돌릴 수 없다")
    void markCanceledAndRevertFailWhenNotCanceling() {
        // given
        Order paid = paidOrder();

        // when // then
        assertThatThrownBy(paid::markCanceled).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::revertToPaid).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("CANCELING 주문은 PAID로 되돌려 다시 취소를 시작할 수 있다")
    void revertToPaid() {
        // given
        Order order = paidOrder();
        order.startCanceling();

        // when
        order.revertToPaid();
        order.startCanceling();

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELING);
    }

    @Test
    @DisplayName("CANCELING 주문은 취소 결과 모름(CANCEL_UNKNOWN)이 되고, 그 상태에서는 다시 취소를 시작하거나 PAID로 되돌릴 수 없다")
    void markCancelUnknown() {
        // given
        Order order = paidOrder();
        order.startCanceling();

        // when
        order.markCancelUnknown();

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThatThrownBy(order::startCanceling).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(order::revertToPaid).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(order::markCanceled).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("CANCELING이 아닌 주문(PAID)은 취소 결과 모름으로 바꿀 수 없다")
    void markCancelUnknownFailsWhenNotCanceling() {
        // given
        Order paid = paidOrder();

        // when // then
        assertThatThrownBy(paid::markCancelUnknown).isInstanceOf(IllegalStateException.class);
    }

    private Order waitingForDepositOrder() {
        Order order = pendingOrder();
        order.startPaying();
        order.markWaitingForDeposit();
        return order;
    }

    private Order paidOrder() {
        Order order = pendingOrder();
        order.startPaying();
        order.markPaid();
        return order;
    }

    @Test
    @DisplayName("PAYING 주문이 실패로 확정되면 FAILED가 되고, 결제 시도 이전(PENDING)으로 돌아가지 않으므로 다시 결제를 시작할 수 없다")
    void failedOrderCannotStartPayingAgain() {
        // given
        Order order = pendingOrder();
        order.startPaying();

        // when
        order.markFailed();

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.FAILED);
        assertThatThrownBy(order::startPaying).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PAYING 주문의 결과를 모르면 PAYMENT_UNKNOWN이 되고, 그 상태에서 다시 결제를 시작할 수 없다")
    void paymentUnknown() {
        // given
        Order order = pendingOrder();
        order.startPaying();

        // when
        order.markPaymentUnknown();

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_UNKNOWN);
        assertThatThrownBy(order::startPaying).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PENDING 주문은 PG 호출 전에 거절되면 바로 FAILED가 되고, PENDING이 아니면 거절할 수 없다")
    void rejectBeforePaying() {
        // given
        Order pending = pendingOrder();
        Order paying = pendingOrder();
        paying.startPaying();

        // when
        pending.rejectBeforePaying();

        // then
        assertThat(pending.getStatus()).isEqualTo(OrderStatus.FAILED);
        assertThatThrownBy(paying::rejectBeforePaying).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PENDING 주문만 만료할 수 있고, 만료된 주문은 결제를 시작할 수 없다")
    void expire() {
        // given
        Order pending = pendingOrder();
        Order paying = pendingOrder();
        paying.startPaying();

        // when
        pending.expire();

        // then
        assertThat(pending.getStatus()).isEqualTo(OrderStatus.EXPIRED);
        assertThatThrownBy(pending::startPaying).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paying::expire).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("승인 대사는 PAYING과 PAYMENT_UNKNOWN 모두에서 PAID 또는 FAILED로 확정할 수 있다")
    void paymentReconciliationTransitions() {
        // given
        Order paying = pendingOrder();
        paying.startPaying();
        Order unknown = pendingOrder();
        unknown.startPaying();
        unknown.markPaymentUnknown();

        // when
        paying.confirmPaidByReconciliation();
        unknown.confirmFailedByReconciliation();

        // then
        assertThat(paying.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(unknown.getStatus()).isEqualTo(OrderStatus.FAILED);
    }

    @Test
    @DisplayName("승인 대사는 이미 확정된 주문(PAID, FAILED)이나 결제를 시작하지 않은 주문(PENDING)을 바꿀 수 없다")
    void paymentReconciliationRejectsOtherStates() {
        // given
        Order pending = pendingOrder();
        Order failed = pendingOrder();
        failed.startPaying();
        failed.markFailed();
        Order paid = pendingOrder();
        paid.startPaying();
        paid.markPaid();

        // when // then
        assertThatThrownBy(pending::confirmPaidByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(failed::confirmPaidByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::confirmFailedByReconciliation).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("취소 대사는 CANCELING과 CANCEL_UNKNOWN 모두에서 CANCELED 또는 PAID로 확정할 수 있고, 그 밖의 상태는 바꿀 수 없다")
    void cancelReconciliationTransitions() {
        // given
        Order canceling = paidOrder();
        canceling.startCanceling();
        Order cancelUnknown = paidOrder();
        cancelUnknown.startCanceling();
        cancelUnknown.markCancelUnknown();
        Order paid = paidOrder();

        // when
        canceling.confirmCanceledByReconciliation();
        cancelUnknown.confirmCancelNotAppliedByReconciliation();

        // then
        assertThat(canceling.getStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(cancelUnknown.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThatThrownBy(paid::confirmCanceledByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceling::confirmCancelNotAppliedByReconciliation).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("취소 대사 조회가 NOT_FOUND_PAYMENT면 CANCELING·CANCEL_UNKNOWN 모두 CANCEL_REVIEW가 되고, 대사 대상이 아니며, 취소를 다시 시작하거나 대사로 확정할 수 없다")
    void cancelReviewEntry() {
        // given
        Order canceling = paidOrder();
        canceling.startCanceling();
        Order cancelUnknown = paidOrder();
        cancelUnknown.startCanceling();
        cancelUnknown.markCancelUnknown();
        Order paid = paidOrder();

        // when
        canceling.markCancelReviewByReconciliation();
        cancelUnknown.markCancelReviewByReconciliation();

        // then
        assertThat(canceling.getStatus()).isEqualTo(OrderStatus.CANCEL_REVIEW);
        assertThat(cancelUnknown.getStatus()).isEqualTo(OrderStatus.CANCEL_REVIEW);
        assertThat(canceling.isAwaitingCancelReconciliation()).isFalse();
        assertThatThrownBy(canceling::startCanceling).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(canceling::confirmCanceledByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::markCancelReviewByReconciliation).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("CANCEL_REVIEW는 사람이 확인한 뒤 CANCEL_UNKNOWN으로만 되돌릴 수 있고, 그 밖의 상태는 되돌릴 수 없다")
    void cancelReviewReopen() {
        // given
        Order review = paidOrder();
        review.startCanceling();
        review.markCancelReviewByReconciliation();
        Order cancelUnknown = paidOrder();
        cancelUnknown.startCanceling();
        cancelUnknown.markCancelUnknown();

        // when
        review.reopenCancelReview();

        // then
        assertThat(review.getStatus()).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThat(review.isAwaitingCancelReconciliation()).isTrue();
        assertThatThrownBy(cancelUnknown::reopenCancelReview).isInstanceOf(IllegalStateException.class);
    }

    // ---- 항목 cancel_status ----

    private Order paidOrderWithTwoItems() {
        Order order = Order.create(1L, List.of(
                new OrderLine(product(7L, 10_000, 5), 1),
                new OrderLine(product(8L, 3_000, 5), 2)));
        order.startPaying();
        order.markPaid();
        return order;
    }

    @Test
    @DisplayName("상품 2개 주문이 취소 완료(CANCELING → CANCELED)되면 두 항목 모두 CANCELED가 된다")
    void markCanceledCancelsAllItems() {
        // given
        Order order = paidOrderWithTwoItems();
        order.startCanceling();

        // when
        order.markCanceled();

        // then
        assertThat(order.getItems()).extracting(OrderItem::getCancelStatus)
                .containsExactly(OrderItemCancelStatus.CANCELED, OrderItemCancelStatus.CANCELED);
    }

    @Test
    @DisplayName("상품 2개 주문이 취소 대사로 CANCELED가 되면(CANCELING·CANCEL_UNKNOWN 모두) 두 항목 모두 CANCELED가 된다")
    void confirmCanceledByReconciliationCancelsAllItems() {
        // given
        Order canceling = paidOrderWithTwoItems();
        canceling.startCanceling();
        Order cancelUnknown = paidOrderWithTwoItems();
        cancelUnknown.startCanceling();
        cancelUnknown.markCancelUnknown();

        // when
        canceling.confirmCanceledByReconciliation();
        cancelUnknown.confirmCanceledByReconciliation();

        // then
        assertThat(canceling.getItems()).extracting(OrderItem::getCancelStatus)
                .containsOnly(OrderItemCancelStatus.CANCELED);
        assertThat(cancelUnknown.getItems()).extracting(OrderItem::getCancelStatus)
                .containsOnly(OrderItemCancelStatus.CANCELED);
    }

    @Test
    @DisplayName("취소가 무산돼 PAID로 돌아가거나(PG 거절·대사), 취소 결과 모름·취소 확인 필요에 있는 동안 항목은 NOT_CANCELED 그대로다")
    void itemsStayNotCanceledUntilCancelConfirmed() {
        // given
        Order reverted = paidOrderWithTwoItems();
        reverted.startCanceling();
        Order notApplied = paidOrderWithTwoItems();
        notApplied.startCanceling();
        notApplied.markCancelUnknown();
        Order review = paidOrderWithTwoItems();
        review.startCanceling();

        // when
        reverted.revertToPaid();
        notApplied.confirmCancelNotAppliedByReconciliation();
        review.markCancelReviewByReconciliation();

        // then
        for (Order order : List.of(reverted, notApplied, review)) {
            assertThat(order.getItems()).extracting(OrderItem::getCancelStatus)
                    .containsOnly(OrderItemCancelStatus.NOT_CANCELED);
        }
    }

    @Test
    @DisplayName("상품 2개 주문이 CANCELING → CANCEL_UNKNOWN → CANCEL_REVIEW(조회 NOT_FOUND_PAYMENT) → 사람이 되돌려 CANCEL_UNKNOWN이 되는 동안 두 항목 모두 NOT_CANCELED 그대로다")
    void itemsStayNotCanceledThroughCancelReviewFromCancelUnknown() {
        // given
        Order order = paidOrderWithTwoItems();
        order.startCanceling();
        order.markCancelUnknown();
        order.markCancelReviewByReconciliation();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCEL_REVIEW);
        assertThat(order.getItems()).extracting(OrderItem::getCancelStatus)
                .containsExactly(OrderItemCancelStatus.NOT_CANCELED, OrderItemCancelStatus.NOT_CANCELED);

        // when
        order.reopenCancelReview();

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCEL_UNKNOWN);
        assertThat(order.getItems()).extracting(OrderItem::getCancelStatus)
                .containsExactly(OrderItemCancelStatus.NOT_CANCELED, OrderItemCancelStatus.NOT_CANCELED);
    }

    @Test
    @DisplayName("주문이 FAILED(결제 시작 거절·승인 실패·대사 실패)나 EXPIRED로 끝나도 항목은 취소된 적이 없으므로 NOT_CANCELED 그대로다")
    void itemsStayNotCanceledWhenFailedOrExpired() {
        // given
        Order rejected = pendingOrder();
        Order failed = pendingOrder();
        failed.startPaying();
        Order reconciledFailed = pendingOrder();
        reconciledFailed.startPaying();
        reconciledFailed.markPaymentUnknown();
        Order expired = pendingOrder();

        // when
        rejected.rejectBeforePaying();
        failed.markFailed();
        reconciledFailed.confirmFailedByReconciliation();
        expired.expire();

        // then
        for (Order order : List.of(rejected, failed, reconciledFailed, expired)) {
            assertThat(order.getItems()).extracting(OrderItem::getCancelStatus)
                    .containsOnly(OrderItemCancelStatus.NOT_CANCELED);
        }
    }

    @Test
    @DisplayName("가상계좌: PAYING → WAITING_FOR_DEPOSIT → PAID (입금 확정)")
    void depositConfirmed() {
        // given
        Order order = pendingOrder();
        order.startPaying();

        // when
        order.markWaitingForDeposit();
        OrderStatus waiting = order.getStatus();
        order.confirmDeposit();

        // then
        assertThat(waiting).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("가상계좌: WAITING_FOR_DEPOSIT에서 입금 기한이 지나면 FAILED(최종)가 되고 다시 결제를 시작할 수 없다")
    void depositExpired() {
        // given
        Order order = pendingOrder();
        order.startPaying();
        order.markWaitingForDeposit();

        // when
        order.expireDeposit();

        // then
        assertThat(order.getStatus()).isEqualTo(OrderStatus.FAILED);
        assertThatThrownBy(order::startPaying).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(order::confirmDeposit).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("입금 전 취소: WAITING_FOR_DEPOSIT → CANCELING → CANCELED, 전 항목 CANCELED (5-4)")
    void cancelBeforeDeposit() {
        // given
        Order order = waitingForDepositOrder();

        // when
        order.startCanceling();
        OrderStatus afterStart = order.getStatus();
        order.markCanceled();

        // then
        assertThat(afterStart).isEqualTo(OrderStatus.CANCELING);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(order.getItems()).extracting(OrderItem::getCancelStatus).containsOnly(OrderItemCancelStatus.CANCELED);
    }

    @Test
    @DisplayName("입금 전 취소 무산: CANCELING은 PG 거절로, CANCELING·CANCEL_UNKNOWN은 대사로 WAITING_FOR_DEPOSIT에 돌아가고 다시 취소를 시작할 수 있다. 항목은 NOT_CANCELED 그대로")
    void cancelBeforeDepositReturnsToWaiting() {
        // given
        Order declined = waitingForDepositOrder();
        declined.startCanceling();
        Order agedCanceling = waitingForDepositOrder();
        agedCanceling.startCanceling();
        Order unknown = waitingForDepositOrder();
        unknown.startCanceling();
        unknown.markCancelUnknown();

        // when
        declined.revertToWaitingForDeposit();
        agedCanceling.confirmCancelNotAppliedBeforeDepositByReconciliation();
        unknown.confirmCancelNotAppliedBeforeDepositByReconciliation();

        // then
        for (Order order : List.of(declined, agedCanceling, unknown)) {
            assertThat(order.getStatus()).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
            assertThat(order.getItems()).extracting(OrderItem::getCancelStatus).containsOnly(OrderItemCancelStatus.NOT_CANCELED);
        }
        declined.startCanceling();
        assertThat(declined.getStatus()).isEqualTo(OrderStatus.CANCELING);
    }

    @Test
    @DisplayName("입금 대기로 되돌리기는 CANCELING(거절)·CANCELING|CANCEL_UNKNOWN(대사)에서만 된다. CANCEL_UNKNOWN은 거절 경로로, WAITING_FOR_DEPOSIT·PAID는 어느 경로로도 안 된다")
    void returnToWaitingRejectsOtherStates() {
        // given
        Order waiting = waitingForDepositOrder();
        Order paid = paidOrder();
        Order unknown = waitingForDepositOrder();
        unknown.startCanceling();
        unknown.markCancelUnknown();

        // when // then
        assertThatThrownBy(waiting::revertToWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::revertToWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(unknown::revertToWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(waiting::confirmCancelNotAppliedBeforeDepositByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::confirmCancelNotAppliedBeforeDepositByReconciliation).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("가상계좌: PAYING이 아니면 입금 대기로, WAITING_FOR_DEPOSIT이 아니면 입금 확정·기한 만료로 바꿀 수 없다")
    void depositTransitionsRejectOtherStates() {
        // given
        Order pending = pendingOrder();
        Order paid = pendingOrder();
        paid.startPaying();
        paid.markPaid();
        Order unknown = pendingOrder();
        unknown.startPaying();
        unknown.markPaymentUnknown();

        // when // then
        assertThatThrownBy(pending::markWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::markWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(unknown::markWaitingForDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::confirmDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(paid::expireDeposit).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(unknown::expireDeposit).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("가상계좌 대사: PAYING·PAYMENT_UNKNOWN은 조회 결과로 WAITING_FOR_DEPOSIT이 되고, 그 밖의 상태는 거절된다")
    void waitingForDepositByReconciliation() {
        // given
        Order paying = pendingOrder();
        paying.startPaying();
        Order unknown = pendingOrder();
        unknown.startPaying();
        unknown.markPaymentUnknown();
        Order paid = pendingOrder();
        paid.startPaying();
        paid.markPaid();
        Order waiting = pendingOrder();
        waiting.startPaying();
        waiting.markWaitingForDeposit();

        // when
        paying.confirmWaitingForDepositByReconciliation();
        unknown.confirmWaitingForDepositByReconciliation();

        // then
        assertThat(paying.getStatus()).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThat(unknown.getStatus()).isEqualTo(OrderStatus.WAITING_FOR_DEPOSIT);
        assertThatThrownBy(paid::confirmWaitingForDepositByReconciliation).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(waiting::confirmWaitingForDepositByReconciliation).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("입금 대기 주문은 새 결제 요청에 \"처리 중\"으로 답할 상태다 (isPaymentInProgressOrDone)")
    void waitingForDepositIsPaymentInProgress() {
        // when // then
        assertThat(OrderStatus.WAITING_FOR_DEPOSIT.isPaymentInProgressOrDone()).isTrue();
    }
}
