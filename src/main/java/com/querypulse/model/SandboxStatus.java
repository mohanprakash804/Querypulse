package com.querypulse.model;

import java.util.List;
import java.util.Map;

/**
 * Snapshot of the sandbox database: row counts and the indexes currently present per table.
 */
public record SandboxStatus(
        boolean seeded,
        long totalRows,
        Map<String, Long> rowCounts,
        Map<String, List<String>> indexes) {
}
