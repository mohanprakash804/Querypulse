package com.querypulse.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Row counts used by the Phase 2 seeder. Bound from {@code querypulse.sandbox.*}.
 */
@ConfigurationProperties(prefix = "querypulse.sandbox")
public record SandboxProperties(
        @DefaultValue("100000") int users,
        @DefaultValue("10000") int products,
        @DefaultValue("1000000") int orders,
        @DefaultValue("2000000") int orderItems,
        @DefaultValue("10000") int batchSize) {
}
