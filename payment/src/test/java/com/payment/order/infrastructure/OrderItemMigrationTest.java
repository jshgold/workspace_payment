package com.payment.order.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;

/**
 * phase-05 5-3: V14(order_item 생성 → 기존 주문 이관 → orders.product_id·quantity 삭제)를 검증한다.
 * <p>
 * V14 이전 스키마에 데이터를 넣어야 하므로 Spring 컨텍스트 없이 JDBC와 Flyway만 쓰고, 공유 컨테이너와 분리한다.
 * (공유 컨테이너는 이미 최신 버전까지 올라가 있다)
 */
class OrderItemMigrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.0")
            .withDatabaseName("payment_migration")
            .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_0900_ai_ci");

    private static long keyboardId;
    private static long mouseId;
    private static long paidOrderId;
    private static long canceledOrderId;
    private static long failedOrderId;
    private static long pendingOrderId;
    private static long repricedOrderId;
    private static long cancelingOrderId;
    private static long cancelReviewOrderId;

    @BeforeAll
    static void setUp() throws SQLException {
        MYSQL.start();

        // given: V13까지 올린 스키마에 단일 상품 주문을 넣는다
        flyway("13").migrate();
        try (Connection conn = connect()) {
            keyboardId = insertProduct(conn, "키보드", 10_000);
            mouseId = insertProduct(conn, "마우스", 3_000);
            paidOrderId = insertLegacyOrder(conn, keyboardId, 3, 30_000, "PAID");
            canceledOrderId = insertLegacyOrder(conn, mouseId, 2, 6_000, "CANCELED");
            failedOrderId = insertLegacyOrder(conn, keyboardId, 1, 10_000, "FAILED");
            pendingOrderId = insertLegacyOrder(conn, mouseId, 5, 15_000, "PENDING");
            // 주문 당시 키보드가 9,000원이었고 그 뒤 지금 가격 10,000원으로 올랐다: 단가는 product.price가 아니라 9,000이어야 한다
            repricedOrderId = insertLegacyOrder(conn, keyboardId, 2, 18_000, "PAID");
            // CANCELED가 아닌 취소 진행·확인 필요 주문: 항목은 아직 취소되지 않았다
            cancelingOrderId = insertLegacyOrder(conn, mouseId, 1, 3_000, "CANCELING");
            cancelReviewOrderId = insertLegacyOrder(conn, keyboardId, 2, 20_000, "CANCEL_REVIEW");
        }

        // when: V14 적용
        flyway("14").migrate();
    }

    @AfterAll
    static void tearDown() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("기존 주문 7건이 항목 1개씩으로 옮겨지고, 단가는 지금 상품 가격이 아니라 total_price / quantity(키보드 2개 18,000원 → 9,000), 수량·상품은 그대로이며, 우리 주문 CANCELED만 항목 CANCELED이고 CANCELING·CANCEL_REVIEW를 포함한 나머지는 NOT_CANCELED다")
    void migratesEachOrderToOneItem() throws SQLException {
        // when
        List<Item> items = items();

        // then
        assertThat(items).containsExactlyInAnyOrder(
                new Item(paidOrderId, keyboardId, 3, 10_000, "NOT_CANCELED"),
                new Item(canceledOrderId, mouseId, 2, 3_000, "CANCELED"),
                new Item(failedOrderId, keyboardId, 1, 10_000, "NOT_CANCELED"),
                new Item(pendingOrderId, mouseId, 5, 3_000, "NOT_CANCELED"),
                new Item(repricedOrderId, keyboardId, 2, 9_000, "NOT_CANCELED"),
                new Item(cancelingOrderId, mouseId, 1, 3_000, "NOT_CANCELED"),
                new Item(cancelReviewOrderId, keyboardId, 2, 10_000, "NOT_CANCELED"));
    }

    @Test
    @DisplayName("이관 후 모든 주문에서 Σ(unit_price × quantity)가 orders.total_price와 같다")
    void itemSumMatchesTotalPrice() throws SQLException {
        // when
        long mismatched = count("""
                SELECT COUNT(*) FROM orders o
                 WHERE o.total_price <> (SELECT COALESCE(SUM(i.unit_price * i.quantity), 0)
                                           FROM order_item i WHERE i.order_id = o.id)
                """);

        // then
        assertThat(mismatched).isZero();
    }

    @Test
    @DisplayName("orders에서 product_id·quantity 컬럼과 fk_orders_product·idx_orders_product_id·ck_orders_quantity가 사라진다")
    void dropsLegacyColumnsAndConstraints() throws SQLException {
        // when
        long columns = count("""
                SELECT COUNT(*) FROM information_schema.columns
                 WHERE table_schema = DATABASE() AND table_name = 'orders'
                   AND column_name IN ('product_id', 'quantity')
                """);
        long constraints = count("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                 WHERE table_schema = DATABASE() AND table_name = 'orders'
                   AND constraint_name IN ('fk_orders_product', 'ck_orders_quantity')
                """);
        long indexes = count("""
                SELECT COUNT(*) FROM information_schema.statistics
                 WHERE table_schema = DATABASE() AND table_name = 'orders'
                   AND index_name = 'idx_orders_product_id'
                """);

        // then
        assertThat(columns).isZero();
        assertThat(constraints).isZero();
        assertThat(indexes).isZero();
    }

    @Test
    @DisplayName("같은 주문에 같은 상품을 두 번 담으면 uk_order_item_order_product로 거절된다")
    void rejectsDuplicateProductInOrder() {
        // when & then (paidOrderId에는 이미 keyboard 항목이 있다)
        assertThatThrownBy(() -> insertItem(paidOrderId, keyboardId, 1, 10_000, "NOT_CANCELED"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("uk_order_item_order_product");
    }

    @Test
    @DisplayName("수량 0, 단가 0, 정의되지 않은 cancel_status는 CHECK 제약으로 거절된다")
    void rejectsInvalidValuesByCheck() {
        // when & then
        assertThatThrownBy(() -> insertItem(paidOrderId, mouseId, 0, 3_000, "NOT_CANCELED"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("ck_order_item_quantity");
        assertThatThrownBy(() -> insertItem(paidOrderId, mouseId, 1, 0, "NOT_CANCELED"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("ck_order_item_unit_price");
        assertThatThrownBy(() -> insertItem(paidOrderId, mouseId, 1, 3_000, "CANCELING"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("ck_order_item_cancel_status");
    }

    @Test
    @DisplayName("없는 주문·상품을 가리키는 항목은 FK로 거절된다")
    void rejectsUnknownOrderOrProduct() {
        // when & then
        assertThatThrownBy(() -> insertItem(999_999L, mouseId, 1, 3_000, "NOT_CANCELED"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("fk_order_item_order");
        assertThatThrownBy(() -> insertItem(paidOrderId, 999_999L, 1, 3_000, "NOT_CANCELED"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("fk_order_item_product");
    }

    private record Item(long orderId, long productId, int quantity, long unitPrice, String cancelStatus) {
    }

    private static Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static long insertProduct(Connection conn, String name, long price) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO product (name, price, stock, status, created_at, updated_at)
                VALUES (?, ?, 10, 'ON_SALE', NOW(6), NOW(6))
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setLong(2, price);
            ps.executeUpdate();
            return generatedId(ps);
        }
    }

    /** V13 스키마(orders.product_id·quantity가 있는)의 주문. */
    private static long insertLegacyOrder(Connection conn, long productId, int quantity, long totalPrice, String status)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO orders (order_no, member_id, product_id, quantity, total_price, status, created_at, updated_at)
                VALUES (?, 100, ?, ?, ?, ?, NOW(6), NOW(6))
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setLong(2, productId);
            ps.setInt(3, quantity);
            ps.setLong(4, totalPrice);
            ps.setString(5, status);
            ps.executeUpdate();
            return generatedId(ps);
        }
    }

    private static void insertItem(long orderId, long productId, int quantity, long unitPrice, String cancelStatus)
            throws SQLException {
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO order_item (order_id, product_id, quantity, unit_price, cancel_status)
                     VALUES (?, ?, ?, ?, ?)
                     """)) {
            ps.setLong(1, orderId);
            ps.setLong(2, productId);
            ps.setInt(3, quantity);
            ps.setLong(4, unitPrice);
            ps.setString(5, cancelStatus);
            ps.executeUpdate();
        }
    }

    private static long generatedId(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.getGeneratedKeys()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static List<Item> items() throws SQLException {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT order_id, product_id, quantity, unit_price, cancel_status FROM order_item")) {
            List<Item> items = new ArrayList<>();
            while (rs.next()) {
                items.add(new Item(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getLong(4), rs.getString(5)));
            }
            return items;
        }
    }

    private static long count(String sql) throws SQLException {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
