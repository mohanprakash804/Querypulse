package com.querypulse.service;

import com.querypulse.config.AnalyzerProperties;
import com.querypulse.exception.UnsafeQueryException;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates that user-submitted SQL is a single, read-only SELECT statement safe to profile.
 */
@Service
public class QueryGuardService {

    private static final Set<String> FORBIDDEN_SCHEMAS = Set.of(
            "mysql", "information_schema", "performance_schema", "sys"
    );

    private static final Pattern DANGEROUS_PATTERN = Pattern.compile(
            "(?i)\\b(SLEEP|BENCHMARK|LOAD_FILE|GET_LOCK|RELEASE_LOCK|INTO\\s+OUTFILE|INTO\\s+DUMPFILE|FOR\\s+UPDATE|LOCK\\s+IN\\s+SHARE\\s+MODE)\\b"
    );

    private final AnalyzerProperties properties;

    public QueryGuardService(AnalyzerProperties properties) {
        this.properties = properties;
    }

    public String validateAndNormalize(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new UnsafeQueryException("SQL query cannot be empty.");
        }

        String trimmed = rawSql.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }

        if (trimmed.isEmpty()) {
            throw new UnsafeQueryException("SQL query cannot be empty.");
        }

        if (trimmed.length() > properties.maxQueryLength()) {
            throw new UnsafeQueryException("SQL query exceeds max allowed length of " + properties.maxQueryLength() + " characters.");
        }

        if (DANGEROUS_PATTERN.matcher(trimmed).find()) {
            throw new UnsafeQueryException("Query contains forbidden locking, file I/O, or sleep/benchmark clauses.");
        }

        Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(trimmed);
        } catch (JSQLParserException ex) {
            throw new UnsafeQueryException("Invalid SQL syntax or multiple statements detected: " + extractParserLine(ex));
        }

        if (!(statement instanceof Select select)) {
            throw new UnsafeQueryException("Only single SELECT queries are allowed in QueryPulse.");
        }

        if (select instanceof PlainSelect plainSelect && plainSelect.getIntoTables() != null && !plainSelect.getIntoTables().isEmpty()) {
            throw new UnsafeQueryException("SELECT ... INTO statements are not allowed.");
        }

        TablesNamesFinder finder = new TablesNamesFinder();
        List<String> tables = finder.getTableList(statement);
        for (String table : tables) {
            String normalized = table.replace("`", "").toLowerCase(Locale.ROOT);
            int dotIdx = normalized.indexOf('.');
            if (dotIdx > 0) {
                String schema = normalized.substring(0, dotIdx);
                if (FORBIDDEN_SCHEMAS.contains(schema)) {
                    throw new UnsafeQueryException("Access to system schema '" + schema + "' is not allowed.");
                }
            }
        }

        return trimmed;
    }

    private static String extractParserLine(JSQLParserException ex) {
        Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
        String msg = cause.getMessage();
        return msg == null ? "parse error" : msg.split("\\R")[0];
    }
}