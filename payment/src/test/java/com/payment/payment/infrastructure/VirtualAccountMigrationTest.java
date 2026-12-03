package com.payment.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
 * phase-05 5-4: V15(payment.method, 입금 대기 상태, payment_virtual_account)를 검증한다.
 * <p>
 * V15 이전 스키마에 결제 행을 넣어야 하므로 Spring 컨텍스트 없이 JDBC와 Flyway만 쓰고, 공유 컨테이너와 분리한다.
 */
class VirtualAccountMigrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.0")
            .withDatabaseName("payment_migration")
            .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_0900_ai_ci");

    private static long approvedPaymentId;
    private static long failedPaymentId;

    @BeforeAll
    static void setUp() throws SQLException {
        MYSQL.start();

        // given: V14까지 올린 스키마에 결제 2건(승인, 실패)
        flyway("14").migrate();
        try (Connection conn = connect()) {
            approvedPaymentId = insertPayment(conn, insertOrder(conn, "PAID"), "APPROVED");
            failedPaymentId = insertPayment(conn, insertOrder(conn, "FAILED"), "FAILED");
        }

        // when: V15 적용
        flyway("15").migrate();
    }

    @AfterAll
    static void tearDown() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("기존 결제 행은 모두 method=CARD로 채워지고 method는 NOT NULL이 된다")
    void existingPaymentsBecomeCard() throws SQLException {
        // when
        List<String> methods = strings("SELECT method FROM payment WHERE id IN ("
                + approvedPaymentId + ", " + failedPaymentId + ")");
        String nullable = strings("""
                SELECT is_nullable FROM information_schema.columns
                 WHERE table_schema = DATABASE() AND table_name = 'payment' AND column_name = 'method'
                """).getFirst();

        // then
        assertThat(methods).containsExactly("CARD", "CARD");
        assertThat(nullable).isEqualTo("NO");
    }

    @Test
    @DisplayName("주문·결제 상태 CHECK가 WAITING_FOR_DEPOSIT을 받고, 정의되지 않은 상태·결제수단은 거절한다")
    void statusAndMethodChecks() throws SQLException {
        // given
        long orderId;
        try (Connection conn = connect()) {
            orderId = insertOrder(conn, "WAITING_FOR_DEPOSIT");
        }

        // when // then
        assertThatCode(() -> insertPaymentWithMethod(orderId, "WAITING_FOR_DEPOSIT", "VIRTUAL_ACCOUNT"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> {
            try (Connection conn = connect()) {
                insertOrder(conn, "DEPOSITED");
            }
        }).isInstanceOf(SQLException.class).hasMessageContaining("ck_orders_status");
        assertThatThrownBy(() -> update("UPDATE payment SET status = 'DEPOSITED' WHERE id = " + approvedPaymentId))
                .isInstanceOf(SQLException.class).hasMessageContaining("ck_payment_status");
        assertThatThrownBy(() -> update("UPDATE payment SET method = 'PHONE' WHERE id = " + approvedPaymentId))
                .isInstanceOf(SQLException.class).hasMessageContaining("ck_payment_method");
    }

    @Test
    @DisplayName("가상계좌 행: secret은 NULL을 받고, 결제 하나에 두 번 만들면 UNIQUE로, 없는 결제면 FK로 거절된다")
    void virtualAccountConstraints() throws SQLException {
        // when
        insertAccount(failedPaymentId, "20", "X1234", null);

        // then
        assertThat(strings("SELECT COALESCE(secret, 'NULL') FROM payment_virtual_account WHERE payment_id = "
                + failedPaymentId)).containsExactly("NULL");
        assertThatThrownBy(() -> insertAccount(failedPaymentId, "20", "X5678", "secret"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("uk_payment_virtual_account_payment_id");
        assertThatThrownBy(() -> insertAccount(999_999L, "20", "X5678", "secret"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("fk_payment_virtual_account_payment");
    }

    @Test
    @DisplayName("가상계좌 행: 은행 코드·계좌번호·입금 기한이 없으면 NOT NULL로 거절된다")
    void virtualAccountNotNull() {
        // when // then
        assertThatThrownBy(() -> insertAccount(approvedPaymentId, null, "X1234", "s"))
                .isInstanceOf(SQLException.class).hasMessageContaining("bank_code");
        assertThatThrownBy(() -> insertAccount(approvedPaymentId, "20", null, "s"))
                .isInstanceOf(SQLException.class).hasMessageContaining("account_number");
        assertThatThrownBy(() -> update("""
                INSERT INTO payment_virtual_account (payment_id, bank_code, account_number, due_date, created_at, updated_at)
                VALUES (%d, '20', 'X1234', NULL, NOW(6), NOW(6))
                """.formatted(approvedPaymentId)))
                .isInstanceOf(SQLException.class).hasMessageContaining("due_date");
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

    private static long insertOrder(Connection conn, String status) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO orders (order_no, member_id, total_price, status, created_at, updated_at)
                VALUES (?, 100, 20000, ?, NOW(6), NOW(6))
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, status);
            ps.executeUpdate();
            return generatedId(ps);
        }
    }

    /** V14 스키마(method 컬럼이 없는)의 결제 행. */
    private static long insertPayment(Connection conn, long orderId, String status) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payment (order_id, payment_key, idempotency_key, amount, status, created_at, updated_at)
                VALUES (?, ?, ?, 20000, ?, NOW(6), NOW(6))
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, orderId);
            ps.setString(2, "pk-" + orderId);
            ps.setString(3, "key-" + orderId);
            ps.setString(4, status);
            ps.executeUpdate();
            return generatedId(ps);
        }
    }

    private static void insertPaymentWithMethod(long orderId, String status, String method) throws SQLException {
        update("""
                INSERT INTO payment (order_id, payment_key, idempotency_key, amount, method, status, created_at, updated_at)
                VALUES (%d, 'pk-%d', 'key-%d', 20000, '%s', '%s', NOW(6), NOW(6))
                """.formatted(orderId, orderId, orderId, method, status));
    }

    private static void insertAccount(long paymentId, String bankCode, String accountNumber, String secret)
            throws SQLException {
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO payment_virtual_account
                         (payment_id, bank_code, account_number, due_date, secret, created_at, updated_at)
                     VALUES (?, ?, ?, NOW(6), ?, NOW(6), NOW(6))
                     """)) {
            ps.setLong(1, paymentId);
            ps.setString(2, bankCode);
            ps.setString(3, accountNumber);
            ps.setString(4, secret);
            ps.executeUpdate();
        }
    }

    private static long generatedId(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.getGeneratedKeys()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void update(String sql) throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    private static List<String> strings(String sql) throws SQLException {
        try (Connection conn = connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getString(1));
            }
            return values;
        }
    }
}
