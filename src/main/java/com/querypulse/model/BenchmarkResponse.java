package com.querypulse.model;

import java.util.List;

public record BenchmarkResponse(
        String normalizedSql,
        List<String> appliedIndexes,
        List<String> droppedIndexes,
        boolean indexesKept,
        int runsPerPhase,
        double beforeTimeMs,
        double afterTimeMs,
        double latencyReductionMs,
        double latencyReductionPct,
        double speedupFactor,
        long beforeRowsExamined,
        long afterRowsExamined,
        int beforeHealthScore,
        int afterHealthScore,
        double beforeCost,
        double afterCost,
        String summary,
        AnalyzeResponse beforeProfile,
        AnalyzeResponse afterProfile) {
}