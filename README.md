**Live Demo:** https://querypulse-production.up.railway.app

# QueryPulse - Automated MySQL Query Profiler & Index Advisor

QueryPulse is a production-grade developer tool for profiling MySQL `SELECT` queries, diagnosing execution plan bottlenecks (`EXPLAIN FORMAT=JSON`), generating Leftmost-Prefix `CREATE INDEX` recommendations via AST parsing (**JSqlParser**), and benchmarking before-and-after latency on a **3.11M-row unindexed sandbox dataset**.

---
## Screenshots
<img width="1919" height="1079" alt="Screenshot 2026-11-30 152409" src="https://github.com/user-attachments/assets/40a49db1-8088-4ce9-aec9-05855e4f6a26" />
<img width="1919" height="1079" alt="Screenshot 2026-11-30 152404" src="https://github.com/user-attachments/assets/f18c626b-e6aa-4f69-ab98-8d4ad06dcf8b" />
<img width="1919" height="1079" alt="Screenshot 2026-11-30 152347" src="https://github.com/user-attachments/assets/9d372817-b160-4e97-9e15-76c085e945e6" />


## Architecture

~~~text
+-----------------------------------------------------------------------+
|              Dark-Mode Developer Dashboard (HTML/CSS/JS + Chart.js)   |
+-----------------------------------+-----------------------------------+
                                    | REST / JSON
                                    v
+-----------------------------------------------------------------------+
|                     Spring Boot 3 Backend (Java 17)                   |
|                                                                       |
|  +---------------------+   +------------------+   +----------------+  |
|  | SandboxSeederService|   | QueryGuardService|   |BenchmarkService|  |
|  | JDBC Batch Seeder   |   | JSqlParser AST   |   | Apply DDL ->   |  |
|  | (103K+ rows/sec)    |   | Read-Only Guard  |   | Profile ->     |  |
|  +----------+----------+   +---------+--------+   | Cleanup / Keep |  |
|             |                        |            +-------+--------+  |
|             |                        v                    |           |
|             |          +---------------------------+      |           |
|             |          |  ExplainProfilerService   |<-----+           |
|             |          |  EXPLAIN FORMAT=JSON +    |                  |
|             |          |  Bottleneck Scoring       |                  |
|             |          +-------------+-------------+                  |
|             |                        |                                |
|             |                        v                                |
|             |          +---------------------------+                  |
|             |          |   IndexAdvisorService     |                  |
|             |          |   Leftmost-Prefix Engine  |                  |
|             |          +-------------+-------------+                  |
+-------------+------------------------+--------------------------------+
              |                        | JDBC (HikariCP +
              v                        v rewriteBatchedStatements=true)
+-----------------------------------------------------------------------+
|             MySQL 8.0 Sandbox (3,110,000 rows, unindexed baseline)    |
|    users (100K)  |  products (10K)  |  orders (1M)  |  order_items (2M) |
+-----------------------------------------------------------------------+
~~~

---

## Key Engineering Features

1. **3.11M-Row High-Throughput JDBC Batch Seeder (`POST /api/sandbox/seed`)**
   - Populates `users` (100K), `products` (10K), `orders` (1M), and `order_items` (2M) **deliberately without secondary indexes or foreign keys** (since InnoDB silently creates indexes on FKs).
   - Uses `rewriteBatchedStatements=true`, manual transaction batching, and session `unique_checks=0` to insert **3.11M rows in ~30 seconds (>103,000 rows/sec)** with live polling progress.

2. **AST-Based SQL Safety Guard (`QueryGuardService`)**
   - Uses **JSqlParser 4.9** to enforce single `SELECT` statements only.
   - Blocks DML/DDL, multi-statement payloads, system schemas (`mysql`, `information_schema`, `performance_schema`, `sys`), `INTO OUTFILE`, `SLEEP()`, `BENCHMARK()`, and locking reads, with `SET SESSION max_execution_time` query timeouts.

3. **Execution Plan Profiler (`POST /api/analyze`)**
   - Executes `EXPLAIN FORMAT=JSON` and measures real query latency in milliseconds.
   - Recursively parses MySQL 8.0's JSON plan tree (including inherited `ordering_operation.using_filesort` and `grouping_operation.using_temporary_table` flags) to detect:
     - `FULL_TABLE_SCAN` (`access_type = ALL`)
     - `FULL_INDEX_SCAN` (`access_type = index`)
     - `USING_FILESORT`
     - `USING_TEMPORARY`
     - `HIGH_ROWS_EXAMINED` & `LOW_FILTER_EFFICIENCY`

4. **Leftmost-Prefix Index Advisor (`IndexAdvisorService`)**
   - Walks the SQL AST (`FROM`, `JOIN ON`, `WHERE`, `GROUP BY`, `ORDER BY`) and resolves table aliases against `information_schema.COLUMNS`.
   - Applies B-Tree **Leftmost-Prefix** column ordering:
     `Equality (=, IN, IS NULL)` -> `Join Keys` -> `GROUP BY / ORDER BY (if no preceding range)` -> `Range (>, >=, <, <=, BETWEEN, prefix LIKE)`.
   - Flags anti-patterns such as non-sargable functions (`YEAR(created_at) = 2025`) and leading-wildcard `LIKE '%...'`.

5. **One-Click Before/After Benchmark Simulator (`POST /api/benchmark`)**
   - Measures baseline latency -> applies validated `CREATE INDEX` DDLs + `ANALYZE TABLE` -> re-runs the query -> calculates latency reduction %, speedup factor, and drops or keeps indexes based on user toggle.

---

## Tech Stack

- **Backend:** Java 17, Spring Boot 3.3.5, Spring Web, Spring JDBC (HikariCP), JSqlParser 4.9, Springdoc OpenAPI
- **Database:** MySQL 8.0
- **Frontend:** HTML5, CSS3 (Dark Mode), Vanilla JavaScript, Chart.js
- **Infrastructure:** Docker & Docker Compose

---

## Quick Start

### 1. Run with Docker Compose
~~~bash
docker compose up -d --build
~~~
- **Dashboard UI:** `http://localhost:8080`
- **Swagger / OpenAPI UI:** `http://localhost:8080/swagger-ui.html`
- **Health Check:** `http://localhost:8080/actuator/health`

### 2. Seed the 3.11M-Row Sandbox
Click **Seed 3.1M Rows** in the dashboard header (or run `POST /api/sandbox/seed`).

### 3. Profile & Benchmark a Slow Query
1. Select the **Orders + Users Join** preset and click **Analyze Query**.
2. Inspect the `FULL_TABLE_SCAN` (~1,000,000 rows) and `USING_FILESORT` warnings.
3. Click **Test & Benchmark Recommended Index** to apply `CREATE INDEX idx_orders_status_created_at ON orders (status, created_at);` and compare before/after latency on Chart.js!

---

## API Reference

| Method | Endpoint | Description |
| :--- | :--- | :--- |
| `GET` | `/api/sandbox/status` | Table row counts, active indexes, and seeder state |
| `POST` | `/api/sandbox/seed` | Trigger async 3.11M-row JDBC batch seeding (`?reset=true` to reseed) |
| `GET` | `/api/sandbox/seed/status` | Poll real-time seeding progress (`rows/sec`, `%`) |
| `DELETE` | `/api/sandbox/indexes` | Drop all secondary indexes to restore unindexed baseline |
| `POST` | `/api/analyze` | Validate SQL, run `EXPLAIN FORMAT=JSON`, detect bottlenecks & recommend indexes |
| `POST` | `/api/benchmark` | Measure Before vs. After query latency with recommended or custom indexes |
