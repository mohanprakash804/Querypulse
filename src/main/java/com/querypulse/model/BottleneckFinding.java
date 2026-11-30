package com.querypulse.model;

/**
 * Human-readable performance bottleneck identified from the MySQL execution plan.
 */
public record BottleneckFinding(
        String code,
        String severity,
        String tableName,
        String title,
        String description) {
}