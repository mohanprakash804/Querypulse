package com.querypulse.model;

import java.util.List;

/**
 * Automated B-Tree index recommendation generated from JSqlParser AST + EXPLAIN analysis.
 */
public record IndexRecommendation(
        String tableName,
        String indexName,
        List<String> columns,
        String createIndexSql,
        String dropIndexSql,
        String impactLevel,
        boolean alreadyCovered,
        String rationale) {
}