package com.querypulse.model;

import java.util.List;

/**
 * Structured representation of a single table access step in MySQL EXPLAIN FORMAT=JSON.
 */
public record ExplainPlanNode(
        String tableName,
        String alias,
        String accessType,
        String keyUsed,
        List<String> possibleKeys,
        String keyLength,
        long rowsExamined,
        double filteredPct,
        double readCost,
        double evalCost,
        boolean usingFilesort,
        boolean usingTemporary,
        boolean usingIndex,
        String attachedCondition,
        String severity) {
}