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

    @PostMapping("/search")
    public ApiResponse<List<Citation>> search(@Valid @RequestBody KnowledgeSearchRequest request) {
        return ApiResponse.ok(knowledgeService.search(request.query(), request.topK()));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
    @GetMapping("/documents")
    public ApiResponse<List<KnowledgeDocumentView>> listDocuments(
            @RequestParam(required = false) KnowledgeDocumentStatus status) {
        return ApiResponse.ok(knowledgeDocumentService.list(status));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
    @GetMapping("/documents/{docKey}")
    public ApiResponse<KnowledgeDocumentView> getDocument(@PathVariable String docKey) {
        return ApiResponse.ok(knowledgeDocumentService.get(docKey));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents")
    public ApiResponse<KnowledgeDocumentView> createDocument(
            @Valid @RequestBody CreateKnowledgeDocumentRequest request) {
        return ApiResponse.ok(knowledgeDocumentService.create(request));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/documents/{docKey}")
    public ApiResponse<KnowledgeDocumentView> updateDocument(
            @PathVariable String docKey,
            @Valid @RequestBody UpdateKnowledgeDocumentRequest request) {
        return ApiResponse.ok(knowledgeDocumentService.update(docKey, request));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents/{docKey}/publish")
    public ApiResponse<KnowledgeDocumentView> publishDocument(@PathVariable String docKey) {
        return ApiResponse.ok(knowledgeDocumentService.publish(docKey));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/documents/{docKey}/archive")
    public ApiResponse<KnowledgeDocumentView> archiveDocument(@PathVariable String docKey) {
        return ApiResponse.ok(knowledgeDocumentService.archive(docKey));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN', 'SERVICE')")
    @PostMapping("/documents/{docKey}/preview")
    public ApiResponse<List<Citation>> previewDocument(
            @PathVariable String docKey,
            @Valid @RequestBody KnowledgeSearchRequest request) {
        return ApiResponse.ok(knowledgeDocumentService.preview(docKey, request));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/reindex")
    public ApiResponse<ReindexResult> reindex() {
        return ApiResponse.ok(knowledgeService.reindex());
    }
}
