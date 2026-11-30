package com.querypulse.service;

import com.querypulse.model.AnalyzeResponse;
import com.querypulse.model.BenchmarkRequest;
import com.querypulse.model.BenchmarkResponse;
import com.querypulse.model.IndexRecommendation;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs Before/After latency benchmarks by applying validated CREATE INDEX DDLs,
 * updating InnoDB statistics, re-profiling, and cleaning up temporary indexes.
 */
@Service
public class BenchmarkService {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkService.class);

    private static final Pattern CREATE_INDEX_PATTERN = Pattern.compile(
            "(?is)^\\s*CREATE\\s+INDEX\\s+`?([a-zA-Z_][a-zA-Z0-9_]*)`?\\s+ON\\s+`?([a-zA-Z_][a-zA-Z0-9_]*)`?\\s*\\(([^)]+)\\)\\s*;?\\s*$"
    );
    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private final JdbcTemplate jdbcTemplate;
    private final QueryGuardService guardService;
    private final ExplainProfilerService profilerService;

    public BenchmarkService(
            JdbcTemplate jdbcTemplate,
            QueryGuardService guardService,
            ExplainProfilerService profilerService) {
        this.jdbcTemplate = jdbcTemplate;
        this.guardService = guardService;
        this.profilerService = profilerService;
    }

    public synchronized BenchmarkResponse benchmark(BenchmarkRequest request) {
        String normalizedSql = guardService.validateAndNormalize(request.sql());
        boolean keepIndexes = Boolean.TRUE.equals(request.keepIndexes());
        int runs = request.runs() == null ? 1 : Math.max(1, Math.min(5, request.runs()));

        // 1. Baseline measurement
        AnalyzeResponse beforeProfile = runAveragedProfile(normalizedSql, runs, true);
        double beforeTimeMs = beforeProfile.executionTimeMs();

        // 2. Determine which CREATE INDEX statements to test
        List<String> rawDdls = new ArrayList<>();
        if (request.createIndexStatements() != null && !request.createIndexStatements().isEmpty()) {
            for (String ddl : request.createIndexStatements()) {
                if (ddl != null && !ddl.isBlank()) {
                    rawDdls.add(ddl.trim());
                }
            }
        } else {
            for (IndexRecommendation rec : beforeProfile.recommendations()) {
                if (!rec.alreadyCovered()) {
                    rawDdls.add(rec.createIndexSql());
                }
            }
        }

        if (rawDdls.isEmpty()) {
            throw new IllegalArgumentException("No new indexes to benchmark â€” query is already covered or no index recommendations were generated.");
        }

        Map<String, Set<String>> schemaColumns = loadSchemaColumns();
        List<IndexSpec> specs = rawDdls.stream().map(ddl -> validateCreateIndex(ddl, schemaColumns)).toList();

        List<IndexSpec> actuallyCreated = new ArrayList<>();
        List<String> appliedStatements = new ArrayList<>();
        List<String> droppedStatements = new ArrayList<>();
        AnalyzeResponse afterProfile;

        try {
            Set<String> touchedTables = new LinkedHashSet<>();
            for (IndexSpec spec : specs) {
                if (!indexExists(spec.tableName, spec.indexName)) {
                    String safeSql = "CREATE INDEX `" + spec.indexName + "` ON `" + spec.tableName + "` ("
                            + String.join(", ", spec.columns.stream().map(c -> "`" + c + "`").toList()) + ")";
                    log.info("Benchmark applying: {}", safeSql);
                    jdbcTemplate.execute(safeSql);
                    actuallyCreated.add(spec);
                    appliedStatements.add(spec.originalNormalizedSql);
                    touchedTables.add(spec.tableName);
                } else {
                    appliedStatements.add(spec.originalNormalizedSql + " /* already existed */");
                }
            }

            if (!touchedTables.isEmpty()) {
                jdbcTemplate.execute("ANALYZE TABLE " + String.join(", ", touchedTables));
            }

            // 3. Optimized measurement
            afterProfile = runAveragedProfile(normalizedSql, runs, false);
        } finally {
            if (!keepIndexes) {
                for (IndexSpec created : actuallyCreated) {
                    try {
                        String dropSql = "DROP INDEX `" + created.indexName + "` ON `" + created.tableName + "`";
                        jdbcTemplate.execute(dropSql);
                        droppedStatements.add("DROP INDEX " + created.indexName + " ON " + created.tableName + ";");
                    } catch (Exception ex) {
                        log.warn("Failed to cleanup index {} on {}: {}", created.indexName, created.tableName, ex.getMessage());
                    }
                }
            }
        }

        double afterTimeMs = afterProfile.executionTimeMs();
        double reductionMs = round2(beforeTimeMs - afterTimeMs);
        double reductionPct = beforeTimeMs > 0
                ? round2(((beforeTimeMs - afterTimeMs) / beforeTimeMs) * 100.0)
                : 0.0;
        double speedup = afterTimeMs > 0 ? round2(beforeTimeMs / afterTimeMs) : 0.0;

        String summary = String.format(Locale.US,
                "Latency improved from %.2f ms to %.2f ms (%.1f%% reduction, %.2fx faster). Rows examined dropped from %,d to %,d.",
                beforeTimeMs, afterTimeMs, reductionPct, speedup,
                beforeProfile.totalRowsExamined(), afterProfile.totalRowsExamined());

        return new BenchmarkResponse(
                normalizedSql,
                appliedStatements,
                droppedStatements,
                keepIndexes,
                runs,
                beforeTimeMs,
                afterTimeMs,
                reductionMs,
                reductionPct,
                speedup,
                beforeProfile.totalRowsExamined(),
                afterProfile.totalRowsExamined(),
                beforeProfile.healthScore(),
                afterProfile.healthScore(),
                beforeProfile.estimatedTotalCost(),
                afterProfile.estimatedTotalCost(),
                summary,
                beforeProfile,
                afterProfile
        );
    }

    public List<String> dropAllSecondaryIndexes() {
        List<IndexPair> toDrop = new ArrayList<>();
        String sql = """
                SELECT DISTINCT TABLE_NAME, INDEX_NAME
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND INDEX_NAME <> 'PRIMARY'
                ORDER BY TABLE_NAME, INDEX_NAME
                """;
        jdbcTemplate.query(sql, (RowCallbackHandler) rs -> {
            String tbl = rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
            String idx = rs.getString("INDEX_NAME");
            if (SandboxStatusService.TABLES.contains(tbl) && SAFE_IDENT.matcher(idx).matches()) {
                toDrop.add(new IndexPair(tbl, idx));
            }
        });

        List<String> dropped = new ArrayList<>();
        for (IndexPair pair : toDrop) {
            jdbcTemplate.execute("DROP INDEX `" + pair.indexName + "` ON `" + pair.tableName + "`");
            dropped.add("DROP INDEX " + pair.indexName + " ON " + pair.tableName + ";");
        }
        return dropped;
    }

    private AnalyzeResponse runAveragedProfile(String normalizedSql, int runs, boolean includeAdvice) {
        AnalyzeResponse last = null;
        double sumMs = 0.0;
        for (int i = 0; i < runs; i++) {
            last = profilerService.profile(normalizedSql, false, includeAdvice && i == 0);
            sumMs += last.executionTimeMs();
        }
        double avgMs = round2(sumMs / runs);
        return new AnalyzeResponse(
                last.normalizedSql(),
                avgMs,
                last.rowsReturned(),
                last.previewRowCount(),
                last.columns(),
                last.previewRows(),
                last.estimatedTotalCost(),
                last.totalRowsExamined(),
                last.healthScore(),
                last.summary(),
                last.planNodes(),
                last.bottlenecks(),
                last.recommendations(),
                last.advisorNotes(),
                last.rawExplainJson()
        );
    }

    private IndexSpec validateCreateIndex(String ddl, Map<String, Set<String>> schemaColumns) {
        Matcher m = CREATE_INDEX_PATTERN.matcher(ddl);
        if (!m.matches()) {
            throw new IllegalArgumentException("Invalid CREATE INDEX syntax. Expected: CREATE INDEX idx_name ON table(col1, col2);");
        }
        try {
            Statement parsed = CCJSqlParserUtil.parse(ddl);
            if (!(parsed instanceof CreateIndex)) {
                throw new IllegalArgumentException("Only CREATE INDEX statements are permitted.");
            }
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid CREATE INDEX statement: " + ex.getMessage());
        }

        String indexName = m.group(1);
        String tableName = m.group(2).toLowerCase(Locale.ROOT);
        if (!SandboxStatusService.TABLES.contains(tableName)) {
            throw new IllegalArgumentException("Table '" + tableName + "' is not a sandbox table.");
        }

        Set<String> validCols = schemaColumns.getOrDefault(tableName, Set.of());
        String[] rawCols = m.group(3).split(",");
        List<String> columns = new ArrayList<>();
        for (String rc : rawCols) {
            String col = rc.replace("`", "").trim().toLowerCase(Locale.ROOT);
            if (!SAFE_IDENT.matcher(col).matches() || !validCols.contains(col)) {
                throw new IllegalArgumentException("Column '" + col + "' does not exist on table '" + tableName + "'.");
            }
            columns.add(col);
        }
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("CREATE INDEX must specify at least one column.");
        }

        String normalized = "CREATE INDEX " + indexName + " ON " + tableName + " (" + String.join(", ", columns) + ");";
        return new IndexSpec(indexName, tableName, columns, normalized);
    }

    private boolean indexExists(String tableName, String indexName) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                Integer.class, tableName, indexName
        );
        return count != null && count > 0;
    }

    private Map<String, Set<String>> loadSchemaColumns() {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        jdbcTemplate.query(
                "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()",
                (RowCallbackHandler) rs -> map
                        .computeIfAbsent(rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>())
                        .add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT))
        );
        return map;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private record IndexSpec(String indexName, String tableName, List<String> columns, String originalNormalizedSql) {
    }

    private record IndexPair(String tableName, String indexName) {
    }
}