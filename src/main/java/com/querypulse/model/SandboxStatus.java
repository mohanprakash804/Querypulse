package com.querypulse.model;

import java.util.List;
import java.util.Map;

/**
 * Snapshot of the sandbox database: row counts, existing indexes, and seeder progress.
 */
public record SandboxStatus(
        boolean seeded,
        long totalRows,
        Map<String, Long> rowCounts,
        Map<String, List<String>> indexes,
        SeedProgress seedProgress) {

    public SandboxStatus(
            boolean seeded,
            long totalRows,
            Map<String, Long> rowCounts,
            Map<String, List<String>> indexes) {
        this(seeded, totalRows, rowCounts, indexes, null);
    }
}