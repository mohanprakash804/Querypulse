package com.querypulse.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypulse.config.AnalyzerProperties;
import com.querypulse.model.AnalyzeResponse;
import com.querypulse.model.BottleneckFinding;
import com.querypulse.model.ExplainPlanNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Executes EXPLAIN FORMAT=JSON, times real query execution, detects bottlenecks,
 * and invokes IndexAdvisorService for AST-based index recommendations.
 */
@Service
public class ExplainProfilerService {

    private static final Logger log = LoggerFactory.getLogger(ExplainProfilerService.class);
    private static final int MAX_PREVIEW_ROWS = 50;

    private final DataSource dataSource;
    private final QueryGuardService guardService;
    private final IndexAdvisorService indexAdvisorService;
    private final AnalyzerProperties properties;
    private final ObjectMapper objectMapper;

    public ExplainProfilerService(
            DataSource dataSource,
            QueryGuardService guardService,
            IndexAdvisorService indexAdvisorService,
            AnalyzerProperties properties,
            ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.guardService = guardService;
        this.indexAdvisorService = indexAdvisorService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public AnalyzeResponse profile(String rawSql, boolean includePreview) {
        return profile(rawSql, includePreview, true);
    }

    public AnalyzeResponse profile(String rawSql, boolean includePreview, boolean includeAdvice) {
        String normalizedSql = guardService.validateAndNormalize(rawSql);

        String rawExplainJson;
        double executionTimeMs;
        long rowsReturned = 0L;
        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> previewRows = new ArrayList<>();

        try (Connection conn = dataSource.getConnection()) {
            boolean originalReadOnly = conn.isReadOnly();
            conn.setReadOnly(true);

            try (Statement stmt = conn.createStatement()) {
                int timeoutMs = properties.queryTimeoutSeconds() * 1000;
                stmt.setQueryTimeout(properties.queryTimeoutSeconds());
                stmt.execute("SET SESSION max_execution_time = " + timeoutMs);

                rawExplainJson = runExplainJson(stmt, normalizedSql);

                stmt.setFetchSize(1000);
                long startNs = System.nanoTime();
                try (ResultSet rs = stmt.executeQuery(normalizedSql)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    for (int c = 1; c <= colCount; c++) {
                        columns.add(meta.getColumnLabel(c));
                    }

                    while (rs.next()) {
                        rowsReturned++;
                        if (includePreview && previewRows.size() < MAX_PREVIEW_ROWS) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int c = 1; c <= colCount; c++) {
                                row.put(columns.get(c - 1), rs.getObject(c));
                            }
                            previewRows.add(row);
                        }
                    }
                }
                long elapsedNs = System.nanoTime() - startNs;
                executionTimeMs = Math.round((elapsedNs / 1_000_000.0) * 100.0) / 100.0;
            } finally {
                try (Statement resetStmt = conn.createStatement()) {
                    resetStmt.execute("SET SESSION max_execution_time = 0");
                } catch (SQLException ignored) {
                }
                conn.setReadOnly(originalReadOnly);
            }
        } catch (SQLSyntaxErrorException ex) {
            throw new IllegalArgumentException("SQL error: " + ex.getMessage());
        } catch (SQLException ex) {
            log.warn("Query execution failed: {}", ex.getMessage());
            throw new IllegalArgumentException("Query execution error: " + ex.getMessage());
        }

        return buildAnalyzeResponse(normalizedSql, executionTimeMs, rowsReturned, columns, previewRows, rawExplainJson, includeAdvice);
    }

    private String runExplainJson(Statement stmt, String sql) throws SQLException {
        try (ResultSet rs = stmt.executeQuery("EXPLAIN FORMAT=JSON " + sql)) {
            if (rs.next()) {
                return rs.getString(1);
            }
            throw new IllegalStateException("MySQL returned no output for EXPLAIN FORMAT=JSON");
        }
    }

    private AnalyzeResponse buildAnalyzeResponse(
            String normalizedSql,
            double executionTimeMs,
            long rowsReturned,
            List<String> columns,
            List<Map<String, Object>> previewRows,
            String rawExplainJson,
            boolean includeAdvice) {

        List<ExplainPlanNode> planNodes = new ArrayList<>();
        double estimatedTotalCost = 0.0;

        try {
            JsonNode root = objectMapper.readTree(rawExplainJson);
            JsonNode queryBlock = root.path("query_block");
            estimatedTotalCost = parseDouble(queryBlock.path("cost_info").path("query_cost"), 0.0);
            extractNodes(queryBlock, false, false, planNodes);
        } catch (Exception ex) {
            log.error("Failed to parse EXPLAIN JSON", ex);
        }

        long totalRowsExamined = planNodes.stream().mapToLong(ExplainPlanNode::rowsExamined).sum();
        List<BottleneckFinding> bottlenecks = detectBottlenecks(planNodes);
        int healthScore = computeHealthScore(planNodes, bottlenecks, executionTimeMs);
        String summary = buildSummary(planNodes, bottlenecks, executionTimeMs, totalRowsExamined);

        IndexAdvisorService.AdvisorResult advisorResult = includeAdvice
                ? indexAdvisorService.advise(normalizedSql, planNodes)
                : new IndexAdvisorService.AdvisorResult(List.of(), List.of());

        return new AnalyzeResponse(
                normalizedSql,
                executionTimeMs,
                rowsReturned,
                previewRows.size(),
                columns,
                previewRows,
                Math.round(estimatedTotalCost * 100.0) / 100.0,
                totalRowsExamined,
                healthScore,
                summary,
                planNodes,
                bottlenecks,
                advisorResult.recommendations(),
                advisorResult.notes(),
                rawExplainJson
        );
    }

    private void extractNodes(JsonNode node, boolean inheritFilesort, boolean inheritTemp, List<ExplainPlanNode> out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                extractNodes(element, inheritFilesort, inheritTemp, out);
            }
            return;
        }

        boolean currentFilesort = inheritFilesort || node.path("using_filesort").asBoolean(false);
        boolean currentTemp = inheritTemp || node.path("using_temporary_table").asBoolean(false);

        if (node.has("table") && node.get("table").isObject()) {
            out.add(parseTableNode(node.get("table"), currentFilesort, currentTemp));
        } else if (node.has("table_name")) {
            out.add(parseTableNode(node, currentFilesort, currentTemp));
        }

        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if ("table".equals(key) || "cost_info".equals(key) || "possible_keys".equals(key) || "used_columns".equals(key)) {
                continue;
            }
            JsonNode child = entry.getValue();
            if (child.isObject() || child.isArray()) {
                extractNodes(child, currentFilesort, currentTemp, out);
            }
        }
    }

    private ExplainPlanNode parseTableNode(JsonNode tbl, boolean inheritFilesort, boolean inheritTemp) {
        String tableName = tbl.path("table_name").asText("unknown");
        String alias = tbl.path("alias").asText(tableName);
        String accessType = tbl.path("access_type").asText("UNKNOWN");
        String keyUsed = tbl.hasNonNull("key") ? tbl.get("key").asText() : null;

        List<String> possibleKeys = new ArrayList<>();
        JsonNode pkNode = tbl.path("possible_keys");
        if (pkNode.isArray()) {
            for (JsonNode pk : pkNode) {
                possibleKeys.add(pk.asText());
            }
        }

        String keyLength = tbl.hasNonNull("key_length") ? tbl.get("key_length").asText() : null;
        long rowsExamined = tbl.has("rows_examined_per_scan")
                ? tbl.path("rows_examined_per_scan").asLong(0L)
                : tbl.path("rows").asLong(0L);
        double filteredPct = parseDouble(tbl.path("filtered"), 100.0);

        JsonNode costInfo = tbl.path("cost_info");
        double readCost = parseDouble(costInfo.path("read_cost"), 0.0);
        double evalCost = parseDouble(costInfo.path("eval_cost"), 0.0);

        boolean usingFilesort = inheritFilesort || tbl.path("using_filesort").asBoolean(false);
        boolean usingTemporary = inheritTemp || tbl.path("using_temporary_table").asBoolean(false);
        boolean usingIndex = tbl.path("using_index").asBoolean(false);
        String attachedCondition = tbl.hasNonNull("attached_condition") ? tbl.get("attached_condition").asText() : null;

        long threshold = properties.rowsExaminedWarningThreshold();
        String severity;
        if (("ALL".equalsIgnoreCase(accessType) && rowsExamined >= threshold)
                || (usingFilesort && rowsExamined >= threshold)) {
            severity = "CRITICAL";
        } else if ("ALL".equalsIgnoreCase(accessType)
                || "index".equalsIgnoreCase(accessType)
                || usingFilesort
                || usingTemporary
                || rowsExamined >= threshold) {
            severity = "WARNING";
        } else {
            severity = "OK";
        }

        return new ExplainPlanNode(
                tableName, alias, accessType, keyUsed, possibleKeys, keyLength,
                rowsExamined, filteredPct, readCost, evalCost,
                usingFilesort, usingTemporary, usingIndex, attachedCondition, severity
        );
    }

    private List<BottleneckFinding> detectBottlenecks(List<ExplainPlanNode> nodes) {
        List<BottleneckFinding> findings = new ArrayList<>();
        long threshold = properties.rowsExaminedWarningThreshold();

        for (ExplainPlanNode n : nodes) {
            if ("ALL".equalsIgnoreCase(n.accessType())) {
                String sev = n.rowsExamined() >= threshold ? "CRITICAL" : "WARNING";
                findings.add(new BottleneckFinding(
                        "FULL_TABLE_SCAN",
                        sev,
                        n.tableName(),
                        "Full Table Scan on `" + n.tableName() + "`",
                        String.format(Locale.US,
                                "MySQL is scanning all ~%,d rows sequentially (access_type=ALL, key=null). Add a selective index on the filter/join columns.",
                                n.rowsExamined())
                ));
            } else if ("index".equalsIgnoreCase(n.accessType())) {
                findings.add(new BottleneckFinding(
                        "FULL_INDEX_SCAN",
                        "WARNING",
                        n.tableName(),
                        "Full Index Scan on `" + n.tableName() + "`",
                        String.format(Locale.US,
                                "MySQL is traversing the entire index '%s' (~%,d entries) instead of seeking via a leading filter column.",
                                n.keyUsed(), n.rowsExamined())
                ));
            }

            if (n.usingFilesort()) {
                findings.add(new BottleneckFinding(
                        "USING_FILESORT",
                        n.rowsExamined() >= threshold ? "CRITICAL" : "WARNING",
                        n.tableName(),
                        "External Sort (Using filesort) on `" + n.tableName() + "`",
                        "MySQL cannot satisfy ORDER BY using an index and must sort matching rows in memory or disk."
                ));
            }

            if (n.usingTemporary()) {
                findings.add(new BottleneckFinding(
                        "USING_TEMPORARY",
                        "WARNING",
                        n.tableName(),
                        "Temporary Table Created (Using temporary) on `" + n.tableName() + "`",
                        "MySQL created an internal temporary table to resolve GROUP BY, DISTINCT, or ORDER BY across joined tables."
                ));
            }

            if (n.rowsExamined() >= threshold && !"ALL".equalsIgnoreCase(n.accessType())) {
                findings.add(new BottleneckFinding(
                        "HIGH_ROWS_EXAMINED",
                        "WARNING",
                        n.tableName(),
                        String.format(Locale.US, "High Rows Examined (%,d) on `%s`", n.rowsExamined(), n.tableName()),
                        "Consider a more selective composite index matching equality filters before range filters."
                ));
            }

            if (n.filteredPct() < 15.0 && n.rowsExamined() > 1000) {
                findings.add(new BottleneckFinding(
                        "LOW_FILTER_EFFICIENCY",
                        "INFO",
                        n.tableName(),
                        String.format(Locale.US, "Low Filter Efficiency (%.1f%%) on `%s`", n.filteredPct(), n.tableName()),
                        "Most scanned rows are discarded after reading. Including additional WHERE columns in a composite index can cut I/O."
                ));
            }
        }
        return findings;
    }

    private int computeHealthScore(List<ExplainPlanNode> nodes, List<BottleneckFinding> findings, double executionTimeMs) {
        int score = 100;
        for (BottleneckFinding f : findings) {
            switch (f.severity()) {
                case "CRITICAL" -> score -= 30;
                case "WARNING" -> score -= 15;
                default -> score -= 5;
            }
        }
        if (executionTimeMs > 1000) {
            score -= 15;
        } else if (executionTimeMs > 250) {
            score -= 5;
        }
        if (nodes.stream().allMatch(n -> "OK".equals(n.severity())) && executionTimeMs < 50) {
            score = Math.max(score, 95);
        }
        return Math.max(0, Math.min(100, score));
    }

    private String buildSummary(List<ExplainPlanNode> nodes, List<BottleneckFinding> findings,
                                double executionTimeMs, long totalRowsExamined) {
        if (findings.isEmpty()) {
            return String.format(Locale.US,
                    "Healthy plan: executed in %.2f ms, examined ~%,d rows with no major bottlenecks.",
                    executionTimeMs, totalRowsExamined);
        }
        long criticals = findings.stream().filter(f -> "CRITICAL".equals(f.severity())).count();
        return String.format(Locale.US,
                "Detected %d bottleneck(s) (%d critical) across %d table step(s); ~%,d rows examined in %.2f ms.",
                findings.size(), criticals, nodes.size(), totalRowsExamined, executionTimeMs);
    }

    private static double parseDouble(JsonNode node, double fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        if (node.isNumber()) {
            return node.asDouble(fallback);
        }
        try {
            return Double.parseDouble(node.asText());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}