package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.common.api.PageResult;
import com.support.agent.model.dto.audit.OperationLogView;
import com.support.agent.service.OperationLogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Operation Logs", description = "操作审计日志")
@RestController
@RequestMapping("/api/v1/operation-logs")
@RequiredArgsConstructor
@Validated
@PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
public class OperationLogController {

    private final OperationLogService operationLogService;

    @Operation(summary = "分页查询操作审计日志",
            description = "按动作和资源类型过滤审计日志。权限：AGENT / ADMIN / SERVICE。")
    @GetMapping
    public ApiResponse<PageResult<OperationLogView>> list(
            @Parameter(description = "按动作过滤", example = "REFUND_DECISION")
            @RequestParam(required = false) String action,
            @Parameter(description = "按资源类型过滤", example = "APPROVAL")
            @RequestParam(required = false) String resourceType,
            @Parameter(description = "页码，从 0 开始", example = "0")
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @Parameter(description = "每页大小，范围 1~100", example = "20")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        var pageable = PageRequest.of(page, size);
        return ApiResponse.ok(PageResult.from(operationLogService.list(action, resourceType, pageable)));
    }
}
