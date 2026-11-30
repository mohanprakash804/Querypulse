package com.querypulse.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class SchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SchemaInitializer.class);
    private final JdbcTemplate jdbcTemplate;

    public SchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS users (
                    id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    email         VARCHAR(255)    NOT NULL,
                    first_name    VARCHAR(100)    NOT NULL,
                    last_name     VARCHAR(100)    NOT NULL,
                    country_code  CHAR(2)         NOT NULL,
                    city          VARCHAR(100)    NOT NULL,
                    status        VARCHAR(20)     NOT NULL DEFAULT 'ACTIVE',
                    created_at    DATETIME        NOT NULL,
                    last_login_at DATETIME            NULL,
                    PRIMARY KEY (id)
                ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS products (
                    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    sku            VARCHAR(32)     NOT NULL,
                    name           VARCHAR(255)    NOT NULL,
                    category       VARCHAR(50)     NOT NULL,
                    brand          VARCHAR(50)     NOT NULL,
                    price          DECIMAL(10, 2)  NOT NULL,
                    stock_quantity INT             NOT NULL DEFAULT 0,
                    is_active      TINYINT(1)      NOT NULL DEFAULT 1,
                    created_at     DATETIME        NOT NULL,
                    PRIMARY KEY (id)
                ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS orders (
                    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    user_id          BIGINT UNSIGNED NOT NULL,
                    status           VARCHAR(20)     NOT NULL,
                    payment_method   VARCHAR(30)     NOT NULL,
                    total_amount     DECIMAL(12, 2)  NOT NULL,
                    shipping_country CHAR(2)         NOT NULL,
                    created_at       DATETIME        NOT NULL,
                    PRIMARY KEY (id)
                ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS order_items (
                    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    order_id   BIGINT UNSIGNED NOT NULL,
                    product_id BIGINT UNSIGNED NOT NULL,
                    quantity   INT             NOT NULL,
                    unit_price DECIMAL(10, 2)  NOT NULL,
                    PRIMARY KEY (id)
                ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
                """);

        log.info("Verified QueryPulse sandbox tables.");
    }
}