package com.querypulse.service;

import com.querypulse.model.ExplainPlanNode;
import com.querypulse.model.IndexRecommendation;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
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
import java.util.regex.Pattern;

/**
 * Rule-based MySQL B-Tree Index Advisor powered by JSqlParser AST analysis.
 * Applies Leftmost-Prefix ordering: Equality -> Join (when needed) -> Sort/Group or Range.
 */
@Service
public class IndexAdvisorService {

    private static final Logger log = LoggerFactory.getLogger(IndexAdvisorService.class);
    private static final int MAX_COMPOSITE_COLUMNS = 4;
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private final JdbcTemplate jdbcTemplate;

    public IndexAdvisorService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public AdvisorResult advise(String normalizedSql, List<ExplainPlanNode> planNodes) {
        Map<String, Set<String>> schemaColumns = loadSchemaColumns();
        Map<String, List<List<String>>> existingIndexes = loadExistingIndexes();

        QueryContext ctx = new QueryContext(schemaColumns);
        try {
            Statement stmt = CCJSqlParserUtil.parse(normalizedSql);
            if (stmt instanceof Select select) {
                inspectSelect(select, ctx);
            }
        } catch (Exception ex) {
            log.warn("JSqlParser AST advisory skipped: {}", ex.getMessage());
            return new AdvisorResult(List.of(), List.of("Could not parse AST for index advice: " + ex.getMessage()));
        }

        Map<String, ExplainPlanNode> planByTable = new LinkedHashMap<>();
        for (ExplainPlanNode node : planNodes) {
            planByTable.putIfAbsent(node.tableName().toLowerCase(Locale.ROOT), node);
        }

        List<IndexRecommendation> recommendations = new ArrayList<>();
        for (String table : ctx.tablesInQuery) {
            TableUsage usage = ctx.usages.get(table);
            if (usage == null || usage.isEmpty()) {
                continue;
            }

            List<List<String>> tableIndexes = existingIndexes.getOrDefault(table, List.of());
            List<String> primaryCols = tableIndexes.isEmpty() ? List.of("id") : tableIndexes.get(0);

            ExplainPlanNode node = planByTable.get(table);
            boolean hasBottleneck = node == null
                    || "ALL".equalsIgnoreCase(node.accessType())
                    || "index".equalsIgnoreCase(node.accessType())
                    || node.usingFilesort()
                    || node.usingTemporary()
                    || !"OK".equalsIgnoreCase(node.severity());

            // Build candidate column sequence using Leftmost-Prefix rules
            LinkedHashSet<String> candidateCols = new LinkedHashSet<>();

            // 1. WHERE equality columns (=, IN, IS NULL)
            for (String eq : usage.equalityCols) {
                if (candidateCols.size() < MAX_COMPOSITE_COLUMNS) {
                    candidateCols.add(eq);
                }
            }

            // 2. JOIN ON columns (skip if already PK/leading column or if joined partner has no filter & is PK)
            for (JoinHint jh : usage.joinHints) {
                if (candidateCols.size() >= MAX_COMPOSITE_COLUMNS) {
                    break;
                }
                if (isLeadingColumnOfAnyIndex(jh.column, tableIndexes)) {
                    continue;
                }
                TableUsage partnerUsage = ctx.usages.get(jh.partnerTable);
                boolean partnerFiltered = partnerUsage != null
                        && (!partnerUsage.equalityCols.isEmpty() || !partnerUsage.rangeCols.isEmpty());
                boolean selfFiltered = !usage.equalityCols.isEmpty() || !usage.rangeCols.isEmpty();

                // If partner table is filtered (or self has no WHERE filter), indexing the JOIN column enables ref lookup
                if (partnerFiltered || !selfFiltered) {
                    candidateCols.add(jh.column);
                }
            }

            // 3. GROUP BY / ORDER BY columns (only append before range; B-Tree stops sorting after a range column)
            boolean hasRange = !usage.rangeCols.isEmpty();
            if (!hasRange) {
                for (String gb : usage.groupByCols) {
                    if (candidateCols.size() < MAX_COMPOSITE_COLUMNS) {
                        candidateCols.add(gb);
                    }
                }
                if (usage.orderByCols.size() <= 2 && usage.sameOrderDirection) {
                    for (String ob : usage.orderByCols) {
                        if (candidateCols.size() < MAX_COMPOSITE_COLUMNS) {
                            candidateCols.add(ob);
                        }
                    }
                }
            } else if (!usage.orderByCols.isEmpty()) {
                ctx.notes.add(String.format(Locale.US,
                        "On `%s`, ORDER BY (%s) was not appended after range filter (%s) because MySQL B-Trees cannot use index order past a range condition.",
                        table, String.join(", ", usage.orderByCols), String.join(", ", usage.rangeCols)));
            }

            // 4. WHERE range columns (>, >=, <, <=, BETWEEN, prefix LIKE)
            for (String rng : usage.rangeCols) {
                if (candidateCols.size() < MAX_COMPOSITE_COLUMNS) {
                    candidateCols.add(rng);
                }
            }

            if (candidateCols.isEmpty()) {
                continue;
            }

            // Skip single-column recommendation if it only recommends the existing PRIMARY KEY
            List<String> cols = new ArrayList<>(candidateCols);
            if (cols.equals(primaryCols)) {
                continue;
            }

            boolean alreadyCovered = isCoveredByExistingIndex(cols, tableIndexes);
            if (alreadyCovered && !hasBottleneck) {
                continue;
            }

            String indexName = buildIndexName(table, cols);
            String colList = String.join(", ", cols);
            String createSql = "CREATE INDEX " + indexName + " ON " + table + " (" + colList + ");";
            String dropSql = "DROP INDEX " + indexName + " ON " + table + ";";

            String impactLevel = determineImpact(node, usage, alreadyCovered);
            String rationale = buildRationale(table, cols, usage, node, alreadyCovered);

            recommendations.add(new IndexRecommendation(
                    table, indexName, cols, createSql, dropSql, impactLevel, alreadyCovered, rationale
            ));
        }

        // Also advise on pure JOIN columns if no WHERE filters existed on any table
        if (recommendations.isEmpty() && planNodes.stream().anyMatch(n -> "ALL".equalsIgnoreCase(n.accessType()))) {
            ctx.notes.add("Query performs a full table scan without selective WHERE/JOIN predicates; consider adding a LIMIT or filtering predicate.");
        }

        return new AdvisorResult(recommendations, new ArrayList<>(ctx.notes));
    }

    private void inspectSelect(Select select, QueryContext ctx) {
        if (select instanceof PlainSelect ps) {
            inspectPlainSelect(ps, ctx);
        } else if (select instanceof SetOperationList sol && sol.getSelects() != null) {
            for (Select sub : sol.getSelects()) {
                inspectSelect(sub, ctx);
            }
        } else if (select instanceof ParenthesedSelect ps && ps.getSelect() != null) {
            inspectSelect(ps.getSelect(), ctx);
        }
    }

    private void inspectPlainSelect(PlainSelect ps, QueryContext ctx) {
        Map<String, String> localAliasMap = new LinkedHashMap<>();

        registerFromItem(ps.getFromItem(), localAliasMap, ctx);
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                registerFromItem(join.getRightItem(), localAliasMap, ctx);
            }
            for (Join join : ps.getJoins()) {
                if (join.getOnExpressions() != null) {
                    for (Expression onExpr : join.getOnExpressions()) {
                        inspectExpression(onExpr, true, localAliasMap, ctx);
                    }
                }
            }
        }

        if (ps.getWhere() != null) {
            inspectExpression(ps.getWhere(), false, localAliasMap, ctx);
        }

        GroupByElement gb = ps.getGroupBy();
        if (gb != null && gb.getGroupByExpressionList() != null) {
            for (Object exprObj : gb.getGroupByExpressionList()) {
                if (exprObj instanceof Expression expr) {
                    ColumnRef ref = resolveColumn(expr, localAliasMap, ctx);
                    if (ref != null) {
                        ctx.usage(ref.table).groupByCols.add(ref.column);
                    }
                }
            }
        }

        if (ps.getOrderByElements() != null) {
            Boolean firstAsc = null;
            boolean sameDir = true;
            List<ColumnRef> orderRefs = new ArrayList<>();
            for (OrderByElement obe : ps.getOrderByElements()) {
                ColumnRef ref = resolveColumn(obe.getExpression(), localAliasMap, ctx);
                if (ref != null) {
                    orderRefs.add(ref);
                    if (firstAsc == null) {
                        firstAsc = obe.isAsc();
                    } else if (firstAsc != obe.isAsc()) {
                        sameDir = false;
                    }
                }
            }
            for (ColumnRef ref : orderRefs) {
                TableUsage u = ctx.usage(ref.table);
                u.orderByCols.add(ref.column);
                u.sameOrderDirection = u.sameOrderDirection && sameDir;
            }
        }
    }

    private void registerFromItem(FromItem fromItem, Map<String, String> aliasMap, QueryContext ctx) {
        if (fromItem instanceof Table table) {
            String realName = cleanId(table.getName());
            if (realName != null && ctx.schemaColumns.containsKey(realName)) {
                ctx.tablesInQuery.add(realName);
                aliasMap.put(realName, realName);
                if (table.getAlias() != null && table.getAlias().getName() != null) {
                    aliasMap.put(cleanId(table.getAlias().getName()), realName);
                }
            }
        } else if (fromItem instanceof ParenthesedSelect sub && sub.getSelect() != null) {
            inspectSelect(sub.getSelect(), ctx);
        }
    }

    private void inspectExpression(Expression expr, boolean inJoinOn, Map<String, String> aliasMap, QueryContext ctx) {
        if (expr == null) {
            return;
        }
        if (expr instanceof Parenthesis p) {
            inspectExpression(p.getExpression(), inJoinOn, aliasMap, ctx);
            return;
        }
        if (expr instanceof NotExpression n) {
            inspectExpression(n.getExpression(), inJoinOn, aliasMap, ctx);
            return;
        }
        if (expr instanceof AndExpression and) {
            inspectExpression(and.getLeftExpression(), inJoinOn, aliasMap, ctx);
            inspectExpression(and.getRightExpression(), inJoinOn, aliasMap, ctx);
            return;
        }
        if (expr instanceof OrExpression or) {
            ctx.notes.add("OR predicate detected: MySQL may struggle to use a single index unless branches are rewritten as UNION ALL or target the same leading column.");
            inspectExpression(or.getLeftExpression(), inJoinOn, aliasMap, ctx);
            inspectExpression(or.getRightExpression(), inJoinOn, aliasMap, ctx);
            return;
        }

        if (expr instanceof EqualsTo eq) {
            ColumnRef left = resolveColumn(eq.getLeftExpression(), aliasMap, ctx);
            ColumnRef right = resolveColumn(eq.getRightExpression(), aliasMap, ctx);
            if (left != null && right != null && !left.table.equals(right.table)) {
                ctx.usage(left.table).joinHints.add(new JoinHint(left.column, right.table));
                ctx.usage(right.table).joinHints.add(new JoinHint(right.column, left.table));
            } else if (left != null && !(eq.getRightExpression() instanceof Column)) {
                ctx.usage(left.table).equalityCols.add(left.column);
            } else if (right != null && !(eq.getLeftExpression() instanceof Column)) {
                ctx.usage(right.table).equalityCols.add(right.column);
            } else {
                checkNonSargableFunction(eq.getLeftExpression(), aliasMap, ctx);
                checkNonSargableFunction(eq.getRightExpression(), aliasMap, ctx);
            }
            return;
        }

        if (expr instanceof InExpression inExpr && !inExpr.isNot()) {
            ColumnRef left = resolveColumn(inExpr.getLeftExpression(), aliasMap, ctx);
            if (left != null) {
                ctx.usage(left.table).equalityCols.add(left.column);
            }
            return;
        }

        if (expr instanceof IsNullExpression isNull && !isNull.isNot()) {
            ColumnRef left = resolveColumn(isNull.getLeftExpression(), aliasMap, ctx);
            if (left != null) {
                ctx.usage(left.table).equalityCols.add(left.column);
            }
            return;
        }

        if (expr instanceof GreaterThan || expr instanceof GreaterThanEquals
                || expr instanceof MinorThan || expr instanceof MinorThanEquals) {
            BinaryExpression bin = (BinaryExpression) expr;
            ColumnRef left = resolveColumn(bin.getLeftExpression(), aliasMap, ctx);
            ColumnRef right = resolveColumn(bin.getRightExpression(), aliasMap, ctx);
            if (left != null && right == null) {
                ctx.usage(left.table).rangeCols.add(left.column);
            } else if (right != null && left == null) {
                ctx.usage(right.table).rangeCols.add(right.column);
            } else {
                checkNonSargableFunction(bin.getLeftExpression(), aliasMap, ctx);
                checkNonSargableFunction(bin.getRightExpression(), aliasMap, ctx);
            }
            return;
        }

        if (expr instanceof Between between && !between.isNot()) {
            ColumnRef left = resolveColumn(between.getLeftExpression(), aliasMap, ctx);
            if (left != null) {
                ctx.usage(left.table).rangeCols.add(left.column);
            }
            return;
        }

        if (expr instanceof LikeExpression like && !like.isNot()) {
            ColumnRef left = resolveColumn(like.getLeftExpression(), aliasMap, ctx);
            if (left != null) {
                if (like.getRightExpression() instanceof StringValue sv) {
                    String pattern = sv.getValue();
                    if (pattern.startsWith("%") || pattern.startsWith("_")) {
                        ctx.notes.add(String.format(Locale.US,
                                "Leading wildcard LIKE '%s' on `%s.%s` cannot use a standard B-Tree index.",
                                pattern, left.table, left.column));
                    } else {
                        ctx.usage(left.table).rangeCols.add(left.column);
                    }
                } else {
                    ctx.usage(left.table).rangeCols.add(left.column);
                }
            }
        }
    }

    private void checkNonSargableFunction(Expression expr, Map<String, String> aliasMap, QueryContext ctx) {
        if (expr instanceof Function fn && fn.getParameters() != null) {
            for (Object param : fn.getParameters()) {
                if (param instanceof Expression pExpr) {
                    ColumnRef ref = resolveColumn(pExpr, aliasMap, ctx);
                    if (ref != null) {
                        ctx.notes.add(String.format(Locale.US,
                                "Non-sargable predicate `%s(%s.%s)` wraps a column in a function, preventing B-Tree index seeks. Rewrite as a range comparison if possible.",
                                fn.getName(), ref.table, ref.column));
                    }
                }
            }
        }
    }

    private ColumnRef resolveColumn(Expression expr, Map<String, String> aliasMap, QueryContext ctx) {
        if (!(expr instanceof Column col)) {
            return null;
        }
        String colName = cleanId(col.getColumnName());
        if (colName == null) {
            return null;
        }

        if (col.getTable() != null && col.getTable().getName() != null) {
            String alias = cleanId(col.getTable().getName());
            String table = aliasMap.getOrDefault(alias, alias);
            if (ctx.hasColumn(table, colName)) {
                return new ColumnRef(table, colName);
            }
            return null;
        }

        // Unqualified column: attribute if exactly one table in FROM/JOIN owns this column
        String matchedTable = null;
        for (String table : aliasMap.values()) {
            if (ctx.hasColumn(table, colName)) {
                if (matchedTable != null && !matchedTable.equals(table)) {
                    return null; // ambiguous
                }
                matchedTable = table;
            }
        }
        return matchedTable != null ? new ColumnRef(matchedTable, colName) : null;
    }

    private Map<String, Set<String>> loadSchemaColumns() {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        String sql = """
                SELECT TABLE_NAME, COLUMN_NAME
                FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE()
                ORDER BY TABLE_NAME, ORDINAL_POSITION
                """;
        jdbcTemplate.query(sql, (RowCallbackHandler) rs -> {
            String tbl = rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
            String col = rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
            map.computeIfAbsent(tbl, k -> new LinkedHashSet<>()).add(col);
        });
        return map;
    }

    private Map<String, List<List<String>>> loadExistingIndexes() {
        Map<String, Map<String, List<String>>> grouped = new LinkedHashMap<>();
        String sql = """
                SELECT TABLE_NAME, INDEX_NAME, COLUMN_NAME
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX
                """;
        jdbcTemplate.query(sql, (RowCallbackHandler) rs -> {
            String tbl = rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
            String idx = rs.getString("INDEX_NAME");
            String col = rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
            grouped.computeIfAbsent(tbl, k -> new LinkedHashMap<>())
                    .computeIfAbsent(idx, k -> new ArrayList<>())
                    .add(col);
        });

        Map<String, List<List<String>>> result = new LinkedHashMap<>();
        grouped.forEach((tbl, idxMap) -> result.put(tbl, new ArrayList<>(idxMap.values())));
        return result;
    }

    private static boolean isLeadingColumnOfAnyIndex(String col, List<List<String>> indexes) {
        for (List<String> idxCols : indexes) {
            if (!idxCols.isEmpty() && idxCols.get(0).equalsIgnoreCase(col)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCoveredByExistingIndex(List<String> desiredCols, List<List<String>> existingIndexes) {
        for (List<String> existing : existingIndexes) {
            if (existing.size() >= desiredCols.size()
                    && existing.subList(0, desiredCols.size()).equals(desiredCols)) {
                return true;
            }
        }
        return false;
    }

    private static String buildIndexName(String table, List<String> cols) {
        String raw = "idx_" + table + "_" + String.join("_", cols);
        if (raw.length() <= 60) {
            return raw;
        }
        String hash = Integer.toHexString(raw.hashCode());
        return raw.substring(0, 50) + "_" + hash;
    }

    private static String determineImpact(ExplainPlanNode node, TableUsage usage, boolean alreadyCovered) {
        if (alreadyCovered) {
            return "LOW";
        }
        if (node != null && ("CRITICAL".equalsIgnoreCase(node.severity()) || "ALL".equalsIgnoreCase(node.accessType()))) {
            return "HIGH";
        }
        if (!usage.equalityCols.isEmpty() || !usage.rangeCols.isEmpty()) {
            return "HIGH";
        }
        return "MEDIUM";
    }

    private static String buildRationale(String table, List<String> cols, TableUsage usage,
                                         ExplainPlanNode node, boolean alreadyCovered) {
        if (alreadyCovered) {
            return "An existing index on `" + table + "` already covers leading column(s) (" + String.join(", ", cols) + ").";
        }
        List<String> parts = new ArrayList<>();
        if (!usage.equalityCols.isEmpty()) {
            parts.add("equality filter(s) [" + String.join(", ", usage.equalityCols) + "] placed first for narrowest B-Tree seek");
        }
        List<String> usedJoins = cols.stream()
                .filter(c -> usage.joinHints.stream().anyMatch(j -> j.column.equals(c)) && !usage.equalityCols.contains(c))
                .toList();
        if (!usedJoins.isEmpty()) {
            parts.add("join key [" + String.join(", ", usedJoins) + "] enables indexed nested-loop ref lookups");
        }
        if (usage.rangeCols.isEmpty() && (!usage.groupByCols.isEmpty() || !usage.orderByCols.isEmpty())) {
            parts.add("sort/group columns included in B-Tree order to avoid filesort/temporary tables");
        }
        if (!usage.rangeCols.isEmpty()) {
            parts.add("range predicate [" + String.join(", ", usage.rangeCols) + "] placed last per Leftmost-Prefix rule");
        }
        String scanNote = (node != null && "ALL".equalsIgnoreCase(node.accessType()))
                ? String.format(Locale.US, " Eliminates Full Table Scan (~%,d rows).", node.rowsExamined())
                : "";
        return "Places " + String.join("; ", parts) + "." + scanNote;
    }

    private static String cleanId(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.replace("`", "").trim().toLowerCase(Locale.ROOT);
        return SAFE_IDENTIFIER.matcher(cleaned).matches() ? cleaned : null;
    }

    public record AdvisorResult(List<IndexRecommendation> recommendations, List<String> notes) {
    }

    private record ColumnRef(String table, String column) {
    }

    private record JoinHint(String column, String partnerTable) {
    }

    private static class TableUsage {
        final LinkedHashSet<String> equalityCols = new LinkedHashSet<>();
        final LinkedHashSet<String> rangeCols = new LinkedHashSet<>();
        final LinkedHashSet<String> groupByCols = new LinkedHashSet<>();
        final LinkedHashSet<String> orderByCols = new LinkedHashSet<>();
        final List<JoinHint> joinHints = new ArrayList<>();
        boolean sameOrderDirection = true;

        boolean isEmpty() {
            return equalityCols.isEmpty() && rangeCols.isEmpty() && groupByCols.isEmpty()
                    && orderByCols.isEmpty() && joinHints.isEmpty();
        }
    }

    private static class QueryContext {
        final Map<String, Set<String>> schemaColumns;
        final LinkedHashSet<String> tablesInQuery = new LinkedHashSet<>();
        final Map<String, TableUsage> usages = new LinkedHashMap<>();
        final LinkedHashSet<String> notes = new LinkedHashSet<>();

        QueryContext(Map<String, Set<String>> schemaColumns) {
            this.schemaColumns = schemaColumns;
        }

        boolean hasColumn(String table, String column) {
            Set<String> cols = schemaColumns.get(table);
            return cols != null && cols.contains(column);
        }

        TableUsage usage(String table) {
            return usages.computeIfAbsent(table, k -> new TableUsage());
        }
    }
}