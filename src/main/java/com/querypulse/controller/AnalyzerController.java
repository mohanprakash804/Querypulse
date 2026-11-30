package com.querypulse.controller;

import com.querypulse.model.AnalyzeRequest;
import com.querypulse.model.AnalyzeResponse;
import com.querypulse.service.ExplainProfilerService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
@Tag(name = "Analyzer", description = "SQL safety validation, EXPLAIN FORMAT=JSON profiling, and bottleneck detection")
public class AnalyzerController {

    private final ExplainProfilerService profilerService;

    public AnalyzerController(ExplainProfilerService profilerService) {
        this.profilerService = profilerService;
    }

    @PostMapping("/analyze")
    @Operation(summary = "Profile a MySQL SELECT query with EXPLAIN FORMAT=JSON and measure real execution latency")
    public AnalyzeResponse analyze(@Valid @RequestBody AnalyzeRequest request) {
        boolean includePreview = request.includePreview() == null || request.includePreview();
        return profilerService.profile(request.sql(), includePreview);
    }
}