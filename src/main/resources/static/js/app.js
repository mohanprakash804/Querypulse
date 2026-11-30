const PRESETS = {
    ordersJoin: `SELECT u.email, o.id, o.total_amount, o.created_at
FROM orders o
JOIN users u ON o.user_id = u.id
WHERE o.status = 'DELIVERED'
  AND o.created_at >= '2026-01-20'
ORDER BY o.total_amount DESC
LIMIT 20`,
    usersLookup: `SELECT id, email, first_name, last_name, city
FROM users
WHERE country_code = 'IN'
  AND status = 'ACTIVE'
ORDER BY created_at DESC
LIMIT 50`,
    threeTableAgg: `SELECT p.category, COUNT(*) AS items_sold, SUM(oi.quantity * oi.unit_price) AS revenue
FROM order_items oi
JOIN orders o ON oi.order_id = o.id
JOIN products p ON oi.product_id = p.id
WHERE o.status = 'PAID'
  AND p.category = 'Electronics'
GROUP BY p.category
ORDER BY revenue DESC`,
    paymentFilter: `SELECT id, user_id, total_amount, created_at
FROM orders
WHERE payment_method = 'UPI'
  AND shipping_country = 'IN'
  AND total_amount > 800
LIMIT 50`,
    nonSargable: `SELECT id, user_id, total_amount
FROM orders
WHERE YEAR(created_at) = 2025
  AND status = 'DELIVERED'
LIMIT 50`
};

const el = (id) => document.getElementById(id);

let latencyChart = null;
let rowsChart = null;
let seedPollTimer = null;
let lastRecommendations = [];

document.addEventListener("DOMContentLoaded", () => {
    el("sqlInput").value = PRESETS.ordersJoin;
    bindEvents();
    refreshSandboxStatus();
});

function bindEvents() {
    document.querySelectorAll(".preset-chip").forEach((btn) => {
        btn.addEventListener("click", () => {
            document.querySelectorAll(".preset-chip").forEach((b) => b.classList.remove("active"));
            btn.classList.add("active");
            el("sqlInput").value = PRESETS[btn.dataset.preset];
        });
    });

    el("sqlInput").addEventListener("keydown", (e) => {
        if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
            e.preventDefault();
            runAnalyze();
        }
    });

    el("btnAnalyze").addEventListener("click", runAnalyze);
    el("btnBenchmark").addEventListener("click", () => runBenchmark(null));
    el("btnBenchmarkFromAdvisor").addEventListener("click", () => runBenchmark(null));
    el("btnSeed").addEventListener("click", startSeed);
    el("btnResetIndexes").addEventListener("click", resetIndexes);

    el("btnCopyExplain").addEventListener("click", () => {
        copyText(el("rawExplainJson").textContent, el("btnCopyExplain"));
    });

    document.querySelectorAll(".tab-btn").forEach((btn) => {
        btn.addEventListener("click", () => {
            document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
            document.querySelectorAll(".tab-panel").forEach((p) => p.classList.add("hidden"));
            btn.classList.add("active");
            el(btn.dataset.tab).classList.remove("hidden");
        });
    });
}

async function apiFetch(url, options = {}) {
    const res = await fetch(url, {
        headers: { "Content-Type": "application/json" },
        ...options
    });
    const text = await res.text();
    const data = text ? JSON.parse(text) : {};
    if (!res.ok) {
        throw new Error(data.detail || data.title || `HTTP ${res.status}`);
    }
    return data;
}

async function refreshSandboxStatus() {
    try {
        const status = await apiFetch("/api/sandbox/status");
        for (const [tbl, cnt] of Object.entries(status.rowCounts || {})) {
            const node = el(`cnt-${tbl}`);
            if (node) node.textContent = Number(cnt).toLocaleString();
        }

        let secondaryCount = 0;
        const idxSummary = [];
        for (const [tbl, idxs] of Object.entries(status.indexes || {})) {
            const sec = idxs.filter((i) => i !== "PRIMARY");
            secondaryCount += sec.length;
            if (sec.length > 0) idxSummary.push(`${tbl}: [${sec.join(", ")}]`);
        }

        el("activeIndexesSummary").textContent = secondaryCount === 0
            ? "Active secondary indexes: 0 (Unindexed baseline)"
            : `Active secondary indexes (${secondaryCount}): ${idxSummary.join(" | ")}`;

        const badge = el("sandboxBadge");
        badge.classList.remove("loading", "ready", "warn");
        if (status.seeded) {
            badge.classList.add("ready");
            badge.textContent = `${Number(status.totalRows).toLocaleString()} rows \u2022 ${secondaryCount} secondary idx`;
        } else {
            badge.classList.add("warn");
            badge.textContent = `${Number(status.totalRows).toLocaleString()} rows \u2022 Click Seed 3.1M Rows`;
        }

        if (status.seedProgress && status.seedProgress.state === "RUNNING") {
            renderSeedProgress(status.seedProgress);
            startSeedPolling();
        }
    } catch (err) {
        el("sandboxBadge").textContent = "DB unreachable";
        showAlert(err.message);
    }
}

async function startSeed() {
    hideAlert();
    try {
        const res = await apiFetch("/api/sandbox/seed?reset=false", { method: "POST" });
        renderSeedProgress(res);
        if (res.state === "RUNNING") {
            startSeedPolling();
        } else {
            showAlert(res.message, true);
            refreshSandboxStatus();
        }
    } catch (err) {
        showAlert(err.message);
    }
}

function startSeedPolling() {
    if (seedPollTimer) return;
    seedPollTimer = setInterval(async () => {
        try {
            const p = await apiFetch("/api/sandbox/seed/status");
            renderSeedProgress(p);
            if (p.state !== "RUNNING") {
                clearInterval(seedPollTimer);
                seedPollTimer = null;
                refreshSandboxStatus();
            }
        } catch {
            clearInterval(seedPollTimer);
            seedPollTimer = null;
        }
    }, 800);
}

function renderSeedProgress(p) {
    el("seedBanner").classList.remove("hidden");
    el("seedTitle").textContent = p.state === "COMPLETED"
        ? "Sandbox Seeded Successfully"
        : p.state === "FAILED"
            ? "Seeding Failed"
            : `Seeding table: ${p.currentTable}`;
    el("seedStats").textContent = `${p.percentComplete}% (${Number(p.insertedRows).toLocaleString()} / ${Number(p.targetRows).toLocaleString()} rows \u2022 ${Number(p.rowsPerSecond).toLocaleString()} rows/s)`;
    el("seedProgressBar").style.width = `${p.percentComplete}%`;
    el("seedMessage").textContent = p.message || "";
}

async function resetIndexes() {
    hideAlert();
    try {
        const res = await apiFetch("/api/sandbox/indexes", { method: "DELETE" });
        showAlert(res.message, true);
        refreshSandboxStatus();
    } catch (err) {
        showAlert(err.message);
    }
}

async function runAnalyze() {
    hideAlert();
    const sql = el("sqlInput").value.trim();
    if (!sql) return showAlert("Please enter a SELECT query first.");

    setBusy("btnAnalyze", true, "Profiling...");
    try {
        const data = await apiFetch("/api/analyze", {
            method: "POST",
            body: JSON.stringify({ sql, includePreview: true })
        });
        renderAnalyzeResult(data);
    } catch (err) {
        showAlert(err.message);
    } finally {
        setBusy("btnAnalyze", false, 'Analyze Query <span class="kbd">Ctrl+Enter</span>');
    }
}

async function runBenchmark(customCreateStatements) {
    hideAlert();
    const sql = el("sqlInput").value.trim();
    if (!sql) return showAlert("Please enter a SELECT query first.");

    const keepIndexes = el("keepIndexesToggle").checked;
    const runs = Number(el("runsSelect").value || 1);

    setBusy("btnBenchmark", true, "Benchmarking...");
    setBusy("btnBenchmarkFromAdvisor", true, "Benchmarking...");
    try {
        const data = await apiFetch("/api/benchmark", {
            method: "POST",
            body: JSON.stringify({
                sql,
                createIndexStatements: customCreateStatements,
                keepIndexes,
                runs
            })
        });
        if (data.beforeProfile) {
            renderAnalyzeResult(data.beforeProfile);
        }
        renderBenchmarkResult(data);
        refreshSandboxStatus();
    } catch (err) {
        showAlert(err.message);
    } finally {
        setBusy("btnBenchmark", false, "Test &amp; Benchmark Index");
        setBusy("btnBenchmarkFromAdvisor", false, "Test &amp; Benchmark Recommended Index");
    }
}

function renderAnalyzeResult(data) {
    el("resultsSection").classList.remove("hidden");
    el("detailsSection").classList.remove("hidden");

    el("kpiTime").textContent = `${data.executionTimeMs.toFixed(2)} ms`;
    el("kpiRowsReturned").textContent = `${Number(data.rowsReturned).toLocaleString()} row(s) returned`;
    el("kpiRowsExamined").textContent = Number(data.totalRowsExamined).toLocaleString();
    el("kpiCost").textContent = Number(data.estimatedTotalCost).toLocaleString();

    const health = el("kpiHealth");
    health.textContent = `${data.healthScore} / 100`;
    health.className = "kpi-value mono " + (data.healthScore >= 80 ? "text-green" : data.healthScore >= 50 ? "text-amber" : "text-red");
    el("kpiSummary").textContent = data.summary;

    const planWrap = el("planNodesContainer");
    planWrap.innerHTML = "";
    (data.planNodes || []).forEach((n) => {
        const scanBadge = n.accessType === "ALL"
            ? `<span class="badge badge-red">ALL (Full Scan)</span>`
            : n.accessType === "index"
                ? `<span class="badge badge-amber">index</span>`
                : `<span class="badge badge-green">${escapeHtml(n.accessType)}</span>`;

        const flags = [];
        if (n.keyUsed) flags.push(`<span class="badge badge-green">key: ${escapeHtml(n.keyUsed)}</span>`);
        else flags.push(`<span class="badge badge-red">key: NULL</span>`);
        if (n.usingFilesort) flags.push(`<span class="badge badge-red">Using filesort</span>`);
        if (n.usingTemporary) flags.push(`<span class="badge badge-amber">Using temporary</span>`);
        if (n.usingIndex) flags.push(`<span class="badge badge-blue">Using index (covering)</span>`);

        planWrap.insertAdjacentHTML("beforeend", `
            <div class="plan-node ${escapeHtml(n.severity)}">
                <div class="node-top">
                    <strong>${escapeHtml(n.tableName)} <span class="muted mono">(${escapeHtml(n.alias)})</span></strong>
                    ${scanBadge}
                </div>
                <div class="node-metrics mono">
                    <span>rows: ${Number(n.rowsExamined).toLocaleString()}</span>
                    <span>filtered: ${n.filteredPct}%</span>
                    <span>read_cost: ${n.readCost}</span>
                </div>
                <div class="flags">${flags.join("")}</div>
            </div>
        `);
    });

    const bnWrap = el("bottlenecksContainer");
    const bottlenecks = data.bottlenecks || [];
    el("bottleneckCount").textContent = bottlenecks.length;
    bnWrap.innerHTML = bottlenecks.length === 0
        ? `<div class="plan-node OK"><strong>No bottlenecks detected</strong><p class="muted">Execution plan looks healthy.</p></div>`
        : bottlenecks.map((b) => `
            <div class="finding-card ${escapeHtml(b.severity)}">
                <div class="node-top">
                    <strong>${escapeHtml(b.title)}</strong>
                    <span class="badge ${b.severity === "CRITICAL" ? "badge-red" : b.severity === "WARNING" ? "badge-amber" : "badge-blue"}">${escapeHtml(b.severity)}</span>
                </div>
                <p class="muted" style="margin:0">${escapeHtml(b.description)}</p>
            </div>
        `).join("");

    lastRecommendations = data.recommendations || [];
    const recWrap = el("recommendationsContainer");
    const hasRunnable = lastRecommendations.some((r) => !r.alreadyCovered);
    el("btnBenchmarkFromAdvisor").disabled = !hasRunnable;

    if (lastRecommendations.length === 0) {
        recWrap.innerHTML = `<p class="muted">No new index recommendations generated for this query.</p>`;
    } else {
        recWrap.innerHTML = lastRecommendations.map((r, idx) => `
            <div class="rec-card">
                <div class="node-top">
                    <strong>Table: <code>${escapeHtml(r.tableName)}</code></strong>
                    <div>
                        <span class="badge ${r.alreadyCovered ? "badge-blue" : r.impactLevel === "HIGH" ? "badge-green" : "badge-amber"}">
                            ${r.alreadyCovered ? "ALREADY COVERED" : `${escapeHtml(r.impactLevel)} IMPACT`}
                        </span>
                    </div>
                </div>
                <div class="rec-sql-row">
                    <code>${escapeHtml(r.createIndexSql)}</code>
                    <div style="display:flex;gap:0.4rem">
                        <button class="btn btn-ghost btn-sm" onclick="copyLiteral(${idx}, this)">Copy DDL</button>
                        ${r.alreadyCovered ? "" : `<button class="btn btn-accent btn-sm" onclick="benchmarkSingle(${idx})">Test This Index</button>`}
                    </div>
                </div>
                <p class="muted" style="margin:0">${escapeHtml(r.rationale)}</p>
            </div>
        `).join("");
    }

    const notes = data.advisorNotes || [];
    const notesEl = el("advisorNotesContainer");
    if (notes.length > 0) {
        notesEl.classList.remove("hidden");
        notesEl.innerHTML = `<strong>Advisor Notes:</strong><ul>${notes.map((n) => `<li>${escapeHtml(n)}</li>`).join("")}</ul>`;
    } else {
        notesEl.classList.add("hidden");
    }

    renderPreviewTable(data.columns || [], data.previewRows || [], data.rowsReturned);

    try {
        const pretty = JSON.stringify(JSON.parse(data.rawExplainJson || "{}"), null, 2);
        el("rawExplainJson").textContent = pretty;
    } catch {
        el("rawExplainJson").textContent = data.rawExplainJson || "";
    }
}

window.copyLiteral = (idx, btn) => {
    const rec = lastRecommendations[idx];
    if (rec) copyText(rec.createIndexSql, btn);
};

window.benchmarkSingle = (idx) => {
    const rec = lastRecommendations[idx];
    if (rec) runBenchmark([rec.createIndexSql]);
};

function renderBenchmarkResult(b) {
    const sec = el("benchmarkSection");
    sec.classList.remove("hidden");

    el("benchmarkSummary").textContent = b.summary;
    el("speedupBadge").textContent = `${b.speedupFactor}x Faster (${b.latencyReductionPct}% reduced)`;
    el("benchBeforeMs").textContent = `${b.beforeTimeMs.toFixed(2)} ms`;
    el("benchAfterMs").textContent = `${b.afterTimeMs.toFixed(2)} ms`;
    el("benchReduction").textContent = `-${b.latencyReductionMs.toFixed(2)} ms (${b.latencyReductionPct}%)`;
    el("benchRowsDiff").textContent = `${Number(b.beforeRowsExamined).toLocaleString()} \u2192 ${Number(b.afterRowsExamined).toLocaleString()}`;
    el("benchHealthDiff").textContent = `${b.beforeHealthScore} \u2192 ${b.afterHealthScore}`;

    const applied = (b.appliedIndexes || []).join("  |  ");
    const cleanup = b.indexesKept
        ? "Indexes kept on sandbox tables."
        : `Cleaned up after test: ${(b.droppedIndexes || []).join("  |  ")}`;
    el("benchmarkDdlMeta").innerHTML = `<span>Applied: ${escapeHtml(applied)}</span><span>Status: ${escapeHtml(cleanup)}</span>`;

    renderCharts(b);
    sec.scrollIntoView({ behavior: "smooth", block: "nearest" });
}

function renderCharts(b) {
    if (typeof Chart === "undefined") return;

    const commonOpts = {
        responsive: true,
        maintainAspectRatio: false,
        plugins: { legend: { display: false } },
        scales: {
            x: { ticks: { color: "#cbd5e1" }, grid: { color: "rgba(255,255,255,0.05)" } },
            y: { beginAtZero: true, ticks: { color: "#8fa3c4" }, grid: { color: "rgba(255,255,255,0.08)" } }
        }
    };

    if (latencyChart) latencyChart.destroy();
    latencyChart = new Chart(el("latencyChart"), {
        type: "bar",
        data: {
            labels: ["Before Index", "After Index"],
            datasets: [{
                label: "Latency (ms)",
                data: [b.beforeTimeMs, b.afterTimeMs],
                backgroundColor: ["rgba(239, 68, 68, 0.78)", "rgba(16, 185, 129, 0.85)"],
                borderColor: ["#ef4444", "#10b981"],
                borderWidth: 1,
                borderRadius: 6
            }]
        },
        options: commonOpts
    });

    if (rowsChart) rowsChart.destroy();
    rowsChart = new Chart(el("rowsChart"), {
        type: "bar",
        data: {
            labels: ["Before Index", "After Index"],
            datasets: [{
                label: "Rows Examined",
                data: [b.beforeRowsExamined, b.afterRowsExamined],
                backgroundColor: ["rgba(245, 158, 11, 0.78)", "rgba(59, 130, 246, 0.85)"],
                borderColor: ["#f59e0b", "#3b82f6"],
                borderWidth: 1,
                borderRadius: 6
            }]
        },
        options: commonOpts
    });
}

function renderPreviewTable(columns, rows, totalReturned = 0) {
    const wrap = el("previewTableWrap");
    if (!rows.length) {
        wrap.innerHTML = totalReturned > 0 ? `<p class="muted">${Number(totalReturned).toLocaleString()} row(s) returned. Click <strong>Analyze Query</strong> to preview first 50 rows.</p>` : `<p class="muted">Query returned 0 rows.</p>`;
        return;
    }
    const thead = `<thead><tr>${columns.map((c) => `<th>${escapeHtml(c)}</th>`).join("")}</tr></thead>`;
    const tbody = `<tbody>${rows.map((r) => `<tr>${columns.map((c) => `<td>${escapeHtml(r[c] ?? "NULL")}</td>`).join("")}</tr>`).join("")}</tbody>`;
    wrap.innerHTML = `<table>${thead}${tbody}</table>`;
}

function setBusy(id, busy, html) {
    const btn = el(id);
    btn.disabled = busy;
    btn.innerHTML = html;
}

function showAlert(msg, isSuccess = false) {
    const a = el("alertBanner");
    a.textContent = msg;
    a.className = isSuccess ? "alert success" : "alert";
}

function hideAlert() {
    el("alertBanner").className = "alert hidden";
}

function copyText(text, btn) {
    navigator.clipboard.writeText(text).then(() => {
        const orig = btn.textContent;
        btn.textContent = "Copied!";
        setTimeout(() => { btn.textContent = orig; }, 1400);
    });
}

function escapeHtml(val) {
    return String(val)
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;")
        .replace(/'/g, "&#39;");
}