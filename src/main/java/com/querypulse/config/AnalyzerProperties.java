package com.querypulse.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Guard rails for user-submitted SQL. Bound from {@code querypulse.analyzer.*}.
 */
@ConfigurationProperties(prefix = "querypulse.analyzer")
public record AnalyzerProperties(
        @DefaultValue("30") int queryTimeoutSeconds,
        @DefaultValue("10000") int maxQueryLength,
        @DefaultValue("10000") long rowsExaminedWarningThreshold) {
}
