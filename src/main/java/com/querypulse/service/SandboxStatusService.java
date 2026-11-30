package com.querypulse.service;

import com.querypulse.model.SandboxStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class SandboxStatusService {

    /** Whitelisted sandbox tables; never built from user input. */
    public static final List<String> TABLES = List.of("users", "products", "orders", "order_items");

    private static final String INDEX_SQL = """
            SELECT TABLE_NAME, INDEX_NAME
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
            GROUP BY TABLE_NAME, INDEX_NAME
            ORDER BY TABLE_NAME, INDEX_NAME
            """;

    private final JdbcTemplate jdbc;
    private final SandboxSeederService seederService;

    public SandboxStatusService(JdbcTemplate jdbc, SandboxSeederService seederService) {
        this.jdbc = jdbc;
        this.seederService = seederService;
    }

    public SandboxStatus getStatus() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : TABLES) {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class);
            counts.put(table, count == null ? 0L : count);
        }

        Map<String, List<String>> indexes = new LinkedHashMap<>();
        TABLES.forEach(t -> indexes.put(t, new ArrayList<>()));
        jdbc.query(INDEX_SQL, (RowCallbackHandler) rs -> {
            String table = rs.getString("TABLE_NAME").toLowerCase();
            String index = rs.getString("INDEX_NAME");
            List<String> bucket = indexes.get(table);
            if (bucket != null) {
                bucket.add(index);
            }
        });

        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        boolean seeded = counts.values().stream().allMatch(c -> c > 0);
        return new SandboxStatus(seeded, total, counts, indexes, seederService.getProgress());
    }
}