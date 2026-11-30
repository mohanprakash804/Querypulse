package com.querypulse.model;

import jakarta.validation.constraints.NotBlank;

public record AnalyzeRequest(
        @NotBlank(message = "SQL query must not be blank")
        String sql,
        Boolean includePreview) {
}