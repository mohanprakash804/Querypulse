package com.querypulse.controller;

import com.querypulse.model.BenchmarkRequest;
import com.querypulse.model.BenchmarkResponse;
import com.querypulse.service.BenchmarkService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@Tag(name = "Benchmark", description = "Automated Before/After index benchmarking and secondary index cleanup")
public class BenchmarkController {

    private final BenchmarkService benchmarkService;

    public BenchmarkController(BenchmarkService benchmarkService) {
        this.benchmarkService = benchmarkService;
    }

    @PostMapping("/benchmark")
    @Operation(summary = "Benchmark query before and after applying recommended (or custom) CREATE INDEX statements")
    public BenchmarkResponse benchmark(@Valid @RequestBody BenchmarkRequest request) {
        return benchmarkService.benchmark(request);
    }

    @DeleteMapping("/sandbox/indexes")
    @Operation(summary = "Drop all secondary indexes on sandbox tables to restore the unindexed baseline")
    public Map<String, Object> resetIndexes() {
        List<String> dropped = benchmarkService.dropAllSecondaryIndexes();
        return Map.of(
                "droppedCount", dropped.size(),
                "droppedIndexes", dropped,
                "message", dropped.isEmpty()
                        ? "No secondary indexes found; sandbox is already at unindexed baseline."
                        : "Dropped " + dropped.size() + " secondary index(es)."
        );
    }
}