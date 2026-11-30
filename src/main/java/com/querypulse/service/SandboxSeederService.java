package com.querypulse.service;

import com.querypulse.config.SandboxProperties;
import com.querypulse.model.SeedProgress;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * High-throughput JDBC batch seeder using rewriteBatchedStatements=true and manual transactions.
 */
@Service
public class SandboxSeederService {

    private static final Logger log = LoggerFactory.getLogger(SandboxSeederService.class);

    private static final String[] FIRST_NAMES = {
            "Aarav", "Vivaan", "Aditya", "Vihaan", "Arjun", "Sai", "Reyansh", "Ayaan",
            "Ananya", "Diya", "Isha", "Kavya", "Meera", "Priya", "Riya", "Sneha",
            "Liam", "Noah", "Olivia", "Emma", "Sophia", "Lucas", "Mason", "Ethan"
    };
    private static final String[] LAST_NAMES = {
            "Sharma", "Verma", "Nair", "Iyer", "Patel", "Reddy", "Kumar", "Gupta",
            "Menon", "Rao", "Das", "Bose", "Smith", "Johnson", "Williams", "Brown"
    };
    private static final String[] COUNTRIES = {"IN", "US", "GB", "DE", "CA", "AU", "SG", "JP"};
    private static final String[] CITIES = {
            "Chennai", "Bengaluru", "Mumbai", "Hyderabad", "Pune",
            "New York", "London", "Berlin", "Toronto", "Singapore"
    };
    private static final String[] USER_STATUSES = {"ACTIVE", "ACTIVE", "ACTIVE", "ACTIVE", "INACTIVE", "SUSPENDED"};
    private static final String[] CATEGORIES = {
            "Electronics", "Apparel", "Home & Kitchen", "Books", "Fitness", "Beauty", "Accessories", "Gaming"
    };
    private static final String[] BRANDS = {
            "Apex", "Nova", "PulseTech", "Vertex", "Zenith", "Orbit", "Lumina", "Kinetix"
    };
    private static final String[] ORDER_STATUSES = {
            "DELIVERED", "DELIVERED", "DELIVERED", "PAID", "SHIPPED", "PENDING", "CANCELLED"
    };
    private static final String[] PAYMENT_METHODS = {"CARD", "UPI", "PAYPAL", "COD"};

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final SandboxProperties props;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "querypulse-seeder");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<SeedProgress> progress;

    public SandboxSeederService(DataSource dataSource, JdbcTemplate jdbcTemplate, SandboxProperties props) {
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
        this.props = props;
        this.progress = new AtomicReference<>(SeedProgress.idle(totalTargetRows()));
    }

    public SeedProgress getProgress() {
        return progress.get();
    }

    public boolean isRunning() {
        return running.get();
    }

    public SeedProgress startSeed(boolean reset) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Seeding is already in progress. Check /api/sandbox/seed/status.");
        }

        long target = totalTargetRows();
        if (!reset && isAlreadyPopulated()) {
            running.set(false);
            long existing = getExistingTotalRows();
            SeedProgress done = SeedProgress.completed(existing, existing, 0L,
                    "Sandbox is already populated. Pass ?reset=true to truncate and reseed.");
            progress.set(done);
            return done;
        }

        progress.set(SeedProgress.running("initializing", 0L, target, 0L, "Starting batch data seeding..."));
        executor.submit(() -> runSeed(target));
        return progress.get();
    }

    private void runSeed(long target) {
        long startNs = System.nanoTime();
        long inserted = 0L;
        String currentTable = "truncate";

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);

            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SET SESSION unique_checks = 0");
                stmt.execute("SET SESSION foreign_key_checks = 0");

                progress.set(SeedProgress.running("truncate", 0L, target, elapsedMs(startNs),
                        "Truncating sandbox tables..."));
                stmt.execute("TRUNCATE TABLE order_items");
                stmt.execute("TRUNCATE TABLE orders");
                stmt.execute("TRUNCATE TABLE products");
                stmt.execute("TRUNCATE TABLE users");
                conn.commit();
            }

            currentTable = "users";
            inserted = seedUsers(conn, props.users(), inserted, target, startNs);

            currentTable = "products";
            inserted = seedProducts(conn, props.products(), inserted, target, startNs);

            currentTable = "orders";
            inserted = seedOrders(conn, props.orders(), props.users(), inserted, target, startNs);

            currentTable = "order_items";
            inserted = seedOrderItems(conn, props.orderItems(), props.orders(), props.products(), inserted, target, startNs);

            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SET SESSION unique_checks = 1");
                stmt.execute("SET SESSION foreign_key_checks = 1");
                stmt.execute("ANALYZE TABLE users, products, orders, order_items");
            }
            conn.commit();
            conn.setAutoCommit(originalAutoCommit);

            long elapsed = elapsedMs(startNs);
            SeedProgress done = SeedProgress.completed(inserted, target, elapsed,
                    String.format("Seeded %,d rows across 4 unindexed tables in %.2f seconds.", inserted, elapsed / 1000.0));
            progress.set(done);
            log.info("Sandbox seeding completed: {} rows in {} ms", inserted, elapsed);

        } catch (Exception ex) {
            log.error("Sandbox seeding failed at table {}", currentTable, ex);
            progress.set(SeedProgress.failed(currentTable, inserted, target, elapsedMs(startNs),
                    "Seeding failed at " + currentTable + ": " + ex.getMessage()));
        } finally {
            running.set(false);
        }
    }

    private long seedUsers(Connection conn, int count, long totalSoFar, long target, long startNs) throws SQLException {
        String sql = """
                INSERT INTO users (email, first_name, last_name, country_code, city, status, created_at, last_login_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        LocalDateTime base = LocalDateTime.of(2023, 1, 1, 0, 0);
        int batchSize = props.batchSize();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 1; i <= count; i++) {
                String fn = FIRST_NAMES[rnd.nextInt(FIRST_NAMES.length)];
                String ln = LAST_NAMES[rnd.nextInt(LAST_NAMES.length)];
                LocalDateTime created = base.plusMinutes(rnd.nextInt(1_500_000));
                Timestamp lastLogin = rnd.nextInt(10) < 8 ? Timestamp.valueOf(created.plusDays(rnd.nextInt(180))) : null;

                ps.setString(1, (fn + "." + ln + "." + i + "@example.com").toLowerCase());
                ps.setString(2, fn);
                ps.setString(3, ln);
                ps.setString(4, COUNTRIES[rnd.nextInt(COUNTRIES.length)]);
                ps.setString(5, CITIES[rnd.nextInt(CITIES.length)]);
                ps.setString(6, USER_STATUSES[rnd.nextInt(USER_STATUSES.length)]);
                ps.setTimestamp(7, Timestamp.valueOf(created));
                if (lastLogin != null) {
                    ps.setTimestamp(8, lastLogin);
                } else {
                    ps.setNull(8, java.sql.Types.TIMESTAMP);
                }
                ps.addBatch();

                if (i % batchSize == 0 || i == count) {
                    ps.executeBatch();
                    conn.commit();
                    long currentTotal = totalSoFar + i;
                    progress.set(SeedProgress.running("users", currentTotal, target, elapsedMs(startNs),
                            String.format("Seeding users: %,d / %,d", i, count)));
                }
            }
        }
        return totalSoFar + count;
    }

    private long seedProducts(Connection conn, int count, long totalSoFar, long target, long startNs) throws SQLException {
        String sql = """
                INSERT INTO products (sku, name, category, brand, price, stock_quantity, is_active, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        LocalDateTime base = LocalDateTime.of(2023, 1, 1, 0, 0);
        int batchSize = props.batchSize();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 1; i <= count; i++) {
                String category = CATEGORIES[rnd.nextInt(CATEGORIES.length)];
                String brand = BRANDS[rnd.nextInt(BRANDS.length)];
                BigDecimal price = BigDecimal.valueOf(5.0 + rnd.nextDouble(495.0)).setScale(2, RoundingMode.HALF_UP);

                ps.setString(1, String.format("SKU-%06d", i));
                ps.setString(2, brand + " " + category + " Item #" + i);
                ps.setString(3, category);
                ps.setString(4, brand);
                ps.setBigDecimal(5, price);
                ps.setInt(6, rnd.nextInt(500));
                ps.setInt(7, rnd.nextInt(10) < 9 ? 1 : 0);
                ps.setTimestamp(8, Timestamp.valueOf(base.plusMinutes(rnd.nextInt(1_000_000))));
                ps.addBatch();

                if (i % batchSize == 0 || i == count) {
                    ps.executeBatch();
                    conn.commit();
                    long currentTotal = totalSoFar + i;
                    progress.set(SeedProgress.running("products", currentTotal, target, elapsedMs(startNs),
                            String.format("Seeding products: %,d / %,d", i, count)));
                }
            }
        }
        return totalSoFar + count;
    }

    private long seedOrders(Connection conn, int count, int maxUserId, long totalSoFar, long target, long startNs) throws SQLException {
        String sql = """
                INSERT INTO orders (user_id, status, payment_method, total_amount, shipping_country, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        LocalDateTime base = LocalDateTime.of(2023, 6, 1, 0, 0);
        int batchSize = props.batchSize();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 1; i <= count; i++) {
                long userId = 1 + rnd.nextLong(maxUserId);
                BigDecimal amount = BigDecimal.valueOf(12.0 + rnd.nextDouble(1200.0)).setScale(2, RoundingMode.HALF_UP);
                LocalDateTime created = base.plusSeconds(rnd.nextLong(85_000_000L));

                ps.setLong(1, userId);
                ps.setString(2, ORDER_STATUSES[rnd.nextInt(ORDER_STATUSES.length)]);
                ps.setString(3, PAYMENT_METHODS[rnd.nextInt(PAYMENT_METHODS.length)]);
                ps.setBigDecimal(4, amount);
                ps.setString(5, COUNTRIES[rnd.nextInt(COUNTRIES.length)]);
                ps.setTimestamp(6, Timestamp.valueOf(created));
                ps.addBatch();

                if (i % batchSize == 0 || i == count) {
                    ps.executeBatch();
                    conn.commit();
                    long currentTotal = totalSoFar + i;
                    progress.set(SeedProgress.running("orders", currentTotal, target, elapsedMs(startNs),
                            String.format("Seeding orders: %,d / %,d", i, count)));
                }
            }
        }
        return totalSoFar + count;
    }

    private long seedOrderItems(Connection conn, int count, int maxOrderId, int maxProductId,
                                long totalSoFar, long target, long startNs) throws SQLException {
        String sql = """
                INSERT INTO order_items (order_id, product_id, quantity, unit_price)
                VALUES (?, ?, ?, ?)
                """;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int batchSize = props.batchSize();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 1; i <= count; i++) {
                long orderId = 1 + rnd.nextLong(maxOrderId);
                long productId = 1 + rnd.nextLong(maxProductId);
                int qty = 1 + rnd.nextInt(5);
                BigDecimal unitPrice = BigDecimal.valueOf(5.0 + rnd.nextDouble(400.0)).setScale(2, RoundingMode.HALF_UP);

                ps.setLong(1, orderId);
                ps.setLong(2, productId);
                ps.setInt(3, qty);
                ps.setBigDecimal(4, unitPrice);
                ps.addBatch();

                if (i % batchSize == 0 || i == count) {
                    ps.executeBatch();
                    conn.commit();
                    long currentTotal = totalSoFar + i;
                    progress.set(SeedProgress.running("order_items", currentTotal, target, elapsedMs(startNs),
                            String.format("Seeding order_items: %,d / %,d", i, count)));
                }
            }
        }
        return totalSoFar + count;
    }

    private boolean isAlreadyPopulated() {
        for (String table : SandboxStatusService.TABLES) {
            Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class);
            if (c == null || c == 0L) {
                return false;
            }
        }
        return true;
    }

    private long getExistingTotalRows() {
        long sum = 0L;
        for (String table : SandboxStatusService.TABLES) {
            Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class);
            sum += (c == null ? 0L : c);
        }
        return sum;
    }

    private long totalTargetRows() {
        return (long) props.users() + props.products() + props.orders() + props.orderItems();
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}