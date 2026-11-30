package com.querypulse.controller;

import com.querypulse.model.SandboxStatus;
import com.querypulse.model.SeedProgress;
import com.querypulse.service.SandboxSeederService;
import com.querypulse.service.SandboxStatusService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/sandbox")
@Tag(name = "Sandbox", description = "Sandbox database management and batch data seeding")
public class SandboxController {

    private final SandboxStatusService statusService;
    private final SandboxSeederService seederService;

    public SandboxController(SandboxStatusService statusService, SandboxSeederService seederService) {
        this.statusService = statusService;
        this.seederService = seederService;
    }

    @GetMapping("/status")
    @Operation(summary = "Row counts, existing indexes, and live seeder progress for the sandbox tables")
    public SandboxStatus status() {
        return statusService.getStatus();
    }

    @PostMapping("/seed")
    @Operation(summary = "Populate ~3.11M realistic rows into the unindexed sandbox tables using JDBC batch inserts")
    public ResponseEntity<SeedProgress> seed(@RequestParam(defaultValue = "false") boolean reset) {
        SeedProgress progress = seederService.startSeed(reset);
        HttpStatus code = "RUNNING".equals(progress.state()) ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(code).body(progress);
    }

    @GetMapping("/seed/status")
    @Operation(summary = "Poll real-time progress of the sandbox batch seeder")
    public SeedProgress seedStatus() {
        return seederService.getProgress();
    }
}