package com.querypulse.controller;

import com.querypulse.model.SandboxStatus;
import com.querypulse.service.SandboxStatusService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/sandbox")
@Tag(name = "Sandbox", description = "Sandbox database management")
public class SandboxController {

    private final SandboxStatusService statusService;

    public SandboxController(SandboxStatusService statusService) {
        this.statusService = statusService;
    }

    @GetMapping("/status")
    @Operation(summary = "Row counts and existing indexes for the sandbox tables")
    public SandboxStatus status() {
        return statusService.getStatus();
    }
}
