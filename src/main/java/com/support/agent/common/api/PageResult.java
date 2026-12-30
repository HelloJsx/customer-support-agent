package com.support.agent.common.api;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.springframework.data.domain.Page;

/**
 * Lightweight pagination wrapper that does not leak Spring Data types to clients.
 */
@Schema(description = "分页结果")
public record PageResult<T>(
        @Schema(description = "当前页数据") List<T> items,
        @Schema(description = "当前页码，从 0 开始", example = "0") int page,
        @Schema(description = "每页大小", example = "20") int size,
        @Schema(description = "总记录数", example = "42") long total,
        @Schema(description = "总页数", example = "3") int totalPages) {

    public static <T> PageResult<T> from(Page<T> page) {
        return new PageResult<>(
                page.getContent(),
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages());
    }
}
