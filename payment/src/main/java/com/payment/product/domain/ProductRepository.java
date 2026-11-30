package com.payment.product.domain;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

public interface ProductRepository extends JpaRepository<Product, Long> {

    /**
     * 비관적 락(SELECT ... FOR UPDATE)으로 상품을 조회한다.
     * 다른 트랜잭션은 이 트랜잭션이 커밋/롤백할 때까지 같은 행의 FOR UPDATE 조회 지점에서 대기한다.
     * 락 대기 시간은 3초이며, 초과하면 PessimisticLockingFailureException(계열)이 발생한다.
     * 반드시 @Transactional 안에서 호출해야 한다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select p from Product p where p.id = :id")
    Optional<Product> findByIdForUpdate(@Param("id") Long id);

    /**
     * 여러 상품을 비관적 락으로 <b>id 오름차순</b>으로 잠가 조회한다. (다중 상품 결제 시작, phase-05 5-3)
     * <ul>
     *   <li>InnoDB는 PK 인덱스를 id 순서로 훑으며 행마다 락을 건다. {@code ORDER BY id}로 그 순서를 쿼리에 드러낸다.
     *       모든 경로가 같은 순서로 잠가야 서로 다른 순서로 상품을 담은 주문끼리 데드락이 나지 않는다.</li>
     *   <li>없는 id는 결과에서 빠진다. 개수 비교는 호출하는 쪽이 한다.</li>
     *   <li>락 대기 시간은 {@link #findByIdForUpdate}와 같은 3초다. 반드시 @Transactional 안에서 호출해야 한다.</li>
     * </ul>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select p from Product p where p.id in :ids order by p.id")
    List<Product> findAllByIdInForUpdate(@Param("ids") Collection<Long> ids);

    /**
     * 재고 판정에 필요한 값만 락 없이 한 번에 읽는다. (결제 시작의 락 전 재고 조회)
     * <ul>
     *   <li>엔티티를 만들지 않으므로, 같은 트랜잭션의 뒤이은 {@link #findAllByIdInForUpdate}가 최신 행을 읽는다.</li>
     *   <li>REPEATABLE READ에서는 트랜잭션 첫 일반 읽기 시점의 스냅샷을 본다. 낡은 값일 수 있으므로
     *       "확실히 안 됨"을 거르는 데만 쓰고, 통과하면 락을 잡은 뒤 다시 판정한다.</li>
     *   <li>없는 id는 결과에서 빠진다.</li>
     * </ul>
     */
    @Query("""
            select new com.payment.product.domain.ProductStockSnapshot(p.id, p.stock, p.status, p.deletedAt)
              from Product p
             where p.id in :ids
            """)
    List<ProductStockSnapshot> findStockSnapshots(@Param("ids") Collection<Long> ids);

    /**
     * 조건부 Atomic Update로 재고를 차감한다. (Product.decreaseStock 규칙을 SQL로 옮긴 것)
     * <ul>
     *   <li>WHERE: 삭제되지 않았고, 판매중(ON_SALE)이며, 재고가 충분할 때만 대상이 된다.</li>
     *   <li>SET 순서 주의: MySQL은 SET을 왼쪽에서 오른쪽으로 평가하므로,
     *       status를 stock보다 먼저 두어 "차감 전 stock" 기준(stock - qty = 0)으로 판정한다.</li>
     *   <li>벌크 연산은 영속성 컨텍스트를 거치지 않으므로 clearAutomatically로 1차 캐시를 비운다.</li>
     * </ul>
     *
     * @return 영향받은 행 수. 1이면 성공, 0이면 재고 부족 / 판매 불가 / 없는 상품
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Product p
               set p.status = case when p.stock - :quantity = 0
                                   then com.payment.product.domain.ProductStatus.SOLD_OUT
                                   else p.status end,
                   p.stock = p.stock - :quantity,
                   p.updatedAt = current_timestamp
             where p.id = :id
               and p.deletedAt is null
               and p.status = com.payment.product.domain.ProductStatus.ON_SALE
               and p.stock >= :quantity
            """)
    int decreaseStockIfAvailable(@Param("id") Long id, @Param("quantity") int quantity);

    /**
     * 조건부 Atomic Update로 재고를 복구한다. (Product.increaseStock 규칙을 SQL로 옮긴 것)
     * <ul>
     *   <li>품절(SOLD_OUT)이면 판매중(ON_SALE)으로 되돌리고, 판매중지(STOPPED)는 그대로 둔다.</li>
     *   <li>삭제·판매중지 상품도 복구한다. 이미 차감한 재고를 되돌리는 일이라 상품 상태로 막지 않는다.</li>
     * </ul>
     *
     * @return 영향받은 행 수. 0이면 없는 상품
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update Product p
               set p.status = case when p.status = com.payment.product.domain.ProductStatus.SOLD_OUT
                                   then com.payment.product.domain.ProductStatus.ON_SALE
                                   else p.status end,
                   p.stock = p.stock + :quantity,
                   p.updatedAt = current_timestamp
             where p.id = :id
            """)
    int increaseStock(@Param("id") Long id, @Param("quantity") int quantity);

    /**
     * [락 없음 전략 전용] 읽은 값으로 계산한 재고·상태를 조건 없이 덮어쓴다. (blind write)
     * <ul>
     *   <li>읽은 값을 그대로 덮어써서, 락 없음 전략에서 Lost Update를 그대로 재현하는 데 쓴다.</li>
     *   <li>WHERE에 stock 조건이 없다. 운영 코드에서 쓰면 안 된다.</li>
     * </ul>
     */
    @Modifying
    @Query("""
            update Product p
               set p.stock = :stock,
                   p.status = :status,
                   p.updatedAt = current_timestamp
             where p.id = :id
            """)
    int overwriteStock(@Param("id") Long id, @Param("stock") int stock, @Param("status") ProductStatus status);
}
