package com.querypulse.model;

/**
 * Live progress snapshot of the Phase 2 JDBC batch data seeder.
 */
public record SeedProgress(
        String state,
        String currentTable,
        long insertedRows,
        long targetRows,
        double percentComplete,
        long elapsedMs,
        long rowsPerSecond,
        String message) {

    public static SeedProgress idle(long targetRows) {
        return new SeedProgress("IDLE", "none", 0L, targetRows, 0.0, 0L, 0L, "Seeder not started yet.");
    }

    public static SeedProgress running(String table, long inserted, long target, long elapsedMs, String message) {
        double pct = target > 0 ? Math.min(99.9, Math.round((inserted * 1000.0 / target)) / 10.0) : 0.0;
        long rps = elapsedMs > 0 ? (inserted * 1000L) / elapsedMs : 0L;
        return new SeedProgress("RUNNING", table, inserted, target, pct, elapsedMs, rps, message);
    }

    public static SeedProgress completed(long inserted, long target, long elapsedMs, String message) {
        long rps = elapsedMs > 0 ? (inserted * 1000L) / elapsedMs : 0L;
        return new SeedProgress("COMPLETED", "done", inserted, target, 100.0, elapsedMs, rps, message);
    }

    public static SeedProgress failed(String table, long inserted, long target, long elapsedMs, String message) {
        double pct = target > 0 ? Math.round((inserted * 1000.0 / target)) / 10.0 : 0.0;
        return new SeedProgress("FAILED", table, inserted, target, pct, elapsedMs, 0L, message);
    }
}