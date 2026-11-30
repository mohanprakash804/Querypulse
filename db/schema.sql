-- =============================================================================
-- QueryPulse Sandbox Schema
-- -----------------------------------------------------------------------------
-- DELIBERATELY UNINDEXED: only PRIMARY KEYs exist. No secondary indexes and no
-- FOREIGN KEY constraints (InnoDB silently creates an index for every FK, which
-- would hide the slow-query problems this tool is meant to demonstrate).
--
-- Target volumes (configurable in application.yml, seeded in Phase 2):
--   users 100,000 | products 10,000 | orders 1,000,000 | order_items 2,000,000
--
-- Logical relationships (NOT enforced by constraints):
--   orders.user_id        -> users.id
--   order_items.order_id  -> orders.id
--   order_items.product_id-> products.id
-- =============================================================================

CREATE DATABASE IF NOT EXISTS querypulse_sandbox
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE querypulse_sandbox;

DROP TABLE IF EXISTS order_items;
DROP TABLE IF EXISTS orders;
DROP TABLE IF EXISTS products;
DROP TABLE IF EXISTS users;

CREATE TABLE users (
    id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    email         VARCHAR(255)    NOT NULL,
    first_name    VARCHAR(100)    NOT NULL,
    last_name     VARCHAR(100)    NOT NULL,
    country_code  CHAR(2)         NOT NULL,
    city          VARCHAR(100)    NOT NULL,
    status        VARCHAR(20)     NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE | INACTIVE | SUSPENDED
    created_at    DATETIME        NOT NULL,
    last_login_at DATETIME            NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE products (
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
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE orders (
    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    user_id          BIGINT UNSIGNED NOT NULL,
    status           VARCHAR(20)     NOT NULL,                  -- PENDING | PAID | SHIPPED | DELIVERED | CANCELLED
    payment_method   VARCHAR(30)     NOT NULL,                  -- CARD | UPI | PAYPAL | COD
    total_amount     DECIMAL(12, 2)  NOT NULL,
    shipping_country CHAR(2)         NOT NULL,
    created_at       DATETIME        NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE order_items (
    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    order_id   BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    quantity   INT             NOT NULL,
    unit_price DECIMAL(10, 2)  NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
