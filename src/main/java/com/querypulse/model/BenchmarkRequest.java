package com.querypulse.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import java.util.List;

public record BenchmarkRequest(
        @NotBlank(message = "SQL query must not be blank")
        String sql,
        List<String> createIndexStatements,
        Boolean keepIndexes,
        @Min(value = 1, message = "runs must be between 1 and 5")
        @Max(value = 5, message = "runs must be between 1 and 5")
        Integer runs) {
}