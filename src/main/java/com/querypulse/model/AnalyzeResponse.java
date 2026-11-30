package com.querypulse.model;

import java.util.List;
import java.util.Map;

public record AnalyzeResponse(
        String normalizedSql,
        double executionTimeMs,
        long rowsReturned,
        int previewRowCount,
        List<String> columns,
        List<Map<String, Object>> previewRows,
        double estimatedTotalCost,
        long totalRowsExamined,
        int healthScore,
        String summary,
        List<ExplainPlanNode> planNodes,
        List<BottleneckFinding> bottlenecks,
        List<IndexRecommendation> recommendations,
        List<String> advisorNotes,
        String rawExplainJson) {
}