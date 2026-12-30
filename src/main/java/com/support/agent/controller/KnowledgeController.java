package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.knowledge.CreateKnowledgeDocumentRequest;
import com.support.agent.model.dto.knowledge.KnowledgeDocumentView;
import com.support.agent.model.dto.knowledge.KnowledgeSearchRequest;
import com.support.agent.model.dto.knowledge.ReindexResult;
import com.support.agent.model.dto.knowledge.UpdateKnowledgeDocumentRequest;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.service.KnowledgeDocumentService;
import com.support.agent.service.KnowledgeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Knowledge", description = "知识库检索、文档运营与向量索引")
@RestController
@RequestMapping("/api/v1/knowledge")
@RequiredArgsConstructor
public class KnowledgeController {

    private final KnowledgeService knowledgeService;
    private final KnowledgeDocumentService knowledgeDocumentService;

    @Operation(summary = "知识库检索",
            description = "按关键词/向量检索已发布知识文档并返回引用片段。权限：任意已认证用户。"
                    + "向量检索不可用时自动降级为关键词检索。")
    @PostMapping("/search")
    public ApiResponse<List<Citation>> search(@Valid @RequestBody KnowledgeSearchRequest request) {
        return ApiResponse.ok(knowledgeService.search(request.query(), request.topK()));
    }

    @Operation(summary = "查询知识文档列表",
            description = "按状态列出知识文档。权限：AGENT / ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
    @GetMapping("/documents")
    public ApiResponse<List<KnowledgeDocumentView>> listDocuments(
            @Parameter(description = "按文档状态过滤") @RequestParam(required = false) KnowledgeDocumentStatus status) {
        return ApiResponse.ok(knowledgeDocumentService.list(status));
    }

    @Operation(summary = "查询知识文档详情",
            description = "按 docKey 获取知识文档内容及版本信息。权限：AGENT / ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
    @GetMapping("/documents/{docKey}")
    public ApiResponse<KnowledgeDocumentView> getDocument(
            @Parameter(description = "文档唯一标识", example = "refund-policy") @PathVariable String docKey) {
        return ApiResponse.ok(knowledgeDocumentService.get(docKey));
    }

    @Operation(summary = "创建知识文档",
            description = "创建草稿状态的知识文档。docKey 仅支持字母、数字、点、下划线和连字符。权限：仅 ADMIN。")
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents")
    public ApiResponse<KnowledgeDocumentView> createDocument(
            @Valid @RequestBody CreateKnowledgeDocumentRequest request) {
        return ApiResponse.ok(knowledgeDocumentService.create(request));
    }

    @Operation(summary = "更新知识文档",
            description = "更新知识文档标题与 Markdown 内容。权限：仅 ADMIN。")
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/documents/{docKey}")
    public ApiResponse<KnowledgeDocumentView> updateDocument(
            @Parameter(description = "文档唯一标识", example = "refund-policy") @PathVariable String docKey,
            @Valid @RequestBody UpdateKnowledgeDocumentRequest request) {
        return ApiResponse.ok(knowledgeDocumentService.update(docKey, request));
    }

    @Operation(summary = "发布知识文档",
            description = "将知识文档发布生效。权限：仅 ADMIN。")
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents/{docKey}/publish")
    public ApiResponse<KnowledgeDocumentView> publishDocument(
            @Parameter(description = "文档唯一标识", example = "refund-policy") @PathVariable String docKey) {
        return ApiResponse.ok(knowledgeDocumentService.publish(docKey));
    }

    @Operation(summary = "归档知识文档",
            description = "将知识文档归档下架。权限：仅 ADMIN。")
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents/{docKey}/archive")
    public ApiResponse<KnowledgeDocumentView> archiveDocument(
            @Parameter(description = "文档唯一标识", example = "refund-policy") @PathVariable String docKey) {
        return ApiResponse.ok(knowledgeDocumentService.archive(docKey));
    }

    @Operation(summary = "预览知识文档检索效果",
            description = "对指定文档做草稿预览检索，不写入生效版本。权限：AGENT / ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
    @PostMapping("/documents/{docKey}/preview")
    public ApiResponse<List<Citation>> previewDocument(
            @Parameter(description = "文档唯一标识", example = "refund-policy") @PathVariable String docKey,
            @Valid @RequestBody KnowledgeSearchRequest request) {
        return ApiResponse.ok(knowledgeDocumentService.preview(docKey, request));
    }

    @Operation(summary = "重建知识库向量索引",
            description = "手动重建向量索引；需要启用向量存储（PostgreSQL + pgvector）。权限：ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/reindex")
    public ApiResponse<ReindexResult> reindex() {
        return ApiResponse.ok(knowledgeService.reindex());
    }
}
