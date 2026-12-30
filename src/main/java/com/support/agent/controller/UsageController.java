package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.model.dto.usage.UsageSummaryView;
import com.support.agent.service.LlmUsageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Usage", description = "Token 消耗与成本统计")
@RestController
@RequestMapping("/api/v1/usage")
@RequiredArgsConstructor
public class UsageController {

    private final LlmUsageService llmUsageService;

    @Operation(summary = "查询 Token 用量汇总",
            description = "按时间范围统计 LLM 调用次数、Token 用量与估算成本，并按 Agent 和模型分组。"
                    + "权限：AGENT / ADMIN / SERVICE。")
    @GetMapping("/summary")
    public ApiResponse<UsageSummaryView> summary(
            @Parameter(description = "起始时间（ISO-8601 UTC）", example = "2026-12-01T00:00:00Z")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @Parameter(description = "结束时间（ISO-8601 UTC）", example = "2026-12-31T23:59:59Z")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.ok(llmUsageService.summary(from, to));
    }
}
