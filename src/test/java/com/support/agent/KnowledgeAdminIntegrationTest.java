package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import com.support.agent.service.KnowledgeDocumentService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = "app.refund.outbox.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("local")
class KnowledgeAdminIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private KnowledgeDocumentRepository documentRepository;
    @Autowired
    private KnowledgeDocumentService documentService;

    private final List<String> createdDocKeys = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String docKey : createdDocKeys) {
            documentRepository.findByDocKey(docKey).ifPresent(document -> {
                try {
                    if (document.getStatus() == KnowledgeDocumentStatus.PUBLISHED) {
                        documentService.archive(docKey);
                    }
                } catch (Exception ignored) {
                    // Best-effort cleanup for shared in-memory test database.
                }
                documentRepository.deleteById(document.getId());
            });
        }
        createdDocKeys.clear();
    }

    @Test
    void classpathDocumentsAreSeededAsPublishedAndSearchable() throws Exception {
        KnowledgeDocument seeded = documentRepository.findByDocKey("refund-policy.md").orElseThrow();
        assertThat(seeded.getStatus()).isEqualTo(KnowledgeDocumentStatus.PUBLISHED);
        assertThat(seeded.getTitle()).isEqualTo("退款与退货政策");
        assertThat(seeded.getPublishedAt()).isNotNull();
        assertThat(documentRepository.count()).isGreaterThanOrEqualTo(4);

        mockMvc.perform(post("/api/v1/knowledge/search")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"退款多久到账？\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].source").value("refund-policy.md"))
                .andExpect(jsonPath("$.data[0].headingPath").value(containsString("退款到账时间")));
    }

    @Test
    void adminCanCreateEditPublishArchiveAndSearchWithoutRestart() throws Exception {
        String docKey = "test-live-" + UUID.randomUUID() + ".md";
        String initial = "# 测试政策\n\n## 麒麟协议\n\n麒麟量子协议编号为 QX-7788，仅限测试文档使用。";
        String payload = objectMapper.writeValueAsString(Map.of(
                "docKey", docKey, "title", "测试政策", "contentMd", initial));
        createDocument(docKey, "测试政策", initial)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.docKey").value(docKey));

        mockMvc.perform(post("/api/v1/knowledge/documents")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40000));

        mockMvc.perform(post("/api/v1/knowledge/search")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"麒麟量子协议编号\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        String updated = "# 测试政策\n\n## 麒麟协议\n\n升级版麒麟量子协议编号调整为 QX-9900，仅限测试文档使用。";
        mockMvc.perform(put("/api/v1/knowledge/documents/" + docKey)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "测试政策 V2", "contentMd", updated))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.version").value(org.hamcrest.Matchers.greaterThan(0)));

        mockMvc.perform(post("/api/v1/knowledge/documents/" + docKey + "/publish")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.publishedAt").isNotEmpty());

        mockMvc.perform(post("/api/v1/knowledge/search")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"升级版麒麟量子协议编号\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].source").value(docKey))
                .andExpect(jsonPath("$.data[0].headingPath").value(containsString("麒麟协议")))
                .andExpect(jsonPath("$.data[0].snippet").value(containsString("QX-9900")));

        mockMvc.perform(put("/api/v1/knowledge/documents/" + docKey)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "测试政策 V3", "contentMd", initial))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(40900));

        mockMvc.perform(post("/api/v1/knowledge/documents/" + docKey + "/archive")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ARCHIVED"));

        mockMvc.perform(post("/api/v1/knowledge/search")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"升级版麒麟量子协议编号\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void previewDraftDocumentUsesDraftContentWithoutPublishing() throws Exception {
        String docKey = "test-preview-" + UUID.randomUUID() + ".md";
        String content = "# 预览政策\n\n## 饕餮测试章节\n\n"
                + "饕餮量子校验编号为 TQ-8899，饕餮量子校验仅限测试预览使用，饕餮量子校验请勿外传。";
        createDocument(docKey, "预览政策", content).andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/knowledge/documents/" + docKey + "/preview")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"饕餮量子校验编号\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].source").value(docKey))
                .andExpect(jsonPath("$.data[0].snippet").value(containsString("饕餮量子校验")));

        mockMvc.perform(post("/api/v1/knowledge/search")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"饕餮量子校验编号\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void knowledgeDocumentEndpointsEnforceRoles() throws Exception {
        mockMvc.perform(get("/api/v1/knowledge/documents"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/knowledge/documents")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/knowledge/documents")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());

        String docKey = "test-roles-" + UUID.randomUUID() + ".md";
        String content = "# 权限测试\n\n## 权限章节\n\n权限测试文档内容需要足够长以生成知识分块。";
        String payload = objectMapper.writeValueAsString(Map.of(
                "docKey", docKey, "title", "权限测试", "contentMd", content));

        mockMvc.perform(post("/api/v1/knowledge/documents")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/knowledge/documents")
                        .header("X-Service-Key", "demo-service-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/knowledge/documents")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden());

        createDocument(docKey, "权限测试", content).andExpect(status().isOk());

        mockMvc.perform(put("/api/v1/knowledge/documents/" + docKey)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "改名", "contentMd", content))))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/knowledge/documents/" + docKey + "/publish")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/knowledge/documents/" + docKey + "/publish")
                        .header("X-Service-Key", "demo-service-key"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/knowledge/documents/" + docKey + "/archive")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/knowledge/documents/" + docKey)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"));
    }

    @Test
    void reindexWithoutEmbeddingModelReturnsFriendlyError() throws Exception {
        mockMvc.perform(post("/api/v1/knowledge/reindex")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(40900))
                .andExpect(jsonPath("$.message").value(containsString("AI_ENABLED=true")))
                .andExpect(jsonPath("$.message").value(containsString("docker")))
                .andExpect(jsonPath("$.message").value(containsString("BM25")));
    }

    @Test
    void seededDocumentsExposeDefaultVersionMetadata() throws Exception {
        mockMvc.perform(get("/api/v1/knowledge/documents/refund-policy.md")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.policyKey").value("refund-policy.md"))
                .andExpect(jsonPath("$.data.docVersion").value(1))
                .andExpect(jsonPath("$.data.priority").value(0))
                .andExpect(jsonPath("$.data.effectiveFrom").doesNotExist())
                .andExpect(jsonPath("$.data.effectiveTo").doesNotExist());
    }

    @Test
    void createAndUpdateParseFrontMatterMetadataAndRejectInvalid() throws Exception {
        String docKey = "test-meta-" + UUID.randomUUID() + ".md";
        String content = """
                ---
                policy_key: qa-family
                version: 3
                effective_from: 2026-01-01
                effective_to: 2027-01-01
                priority: 5
                ---
                # 版本元数据测试

                ## 元数据条款

                版本元数据测试文档内容需要足够长以生成知识分块。
                """;
        createDocument(docKey, "版本元数据测试", content)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.policyKey").value("qa-family"))
                .andExpect(jsonPath("$.data.docVersion").value(3))
                .andExpect(jsonPath("$.data.effectiveFrom").value("2026-01-01"))
                .andExpect(jsonPath("$.data.effectiveTo").value("2027-01-01"))
                .andExpect(jsonPath("$.data.priority").value(5));

        String badKey = "test-badmeta-" + UUID.randomUUID() + ".md";
        String bad = "---\nversion: abc\n---\n# 坏文档\n\n内容足够长足够长。";
        mockMvc.perform(post("/api/v1/knowledge/documents")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "docKey", badKey, "title", "坏文档", "contentMd", bad))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40000));

        mockMvc.perform(put("/api/v1/knowledge/documents/" + docKey)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("title", "改名", "contentMd", bad))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40000));
    }

    @Test
    void seedingIsIdempotentAndDoesNotOverwriteExistingRows() {
        assertThat(documentRepository.count()).isGreaterThanOrEqualTo(4);
        assertThat(documentService.seedFromClasspathIfMissing()).isZero();
        KnowledgeDocument seeded = documentRepository.findByDocKey("refund-policy.md").orElseThrow();
        assertThat(seeded.getPolicyKey()).isEqualTo("refund-policy.md");
        assertThat(seeded.getDocVersion()).isEqualTo(1);
    }

    private ResultActions createDocument(String docKey, String title, String content) throws Exception {
        createdDocKeys.add(docKey);
        return mockMvc.perform(post("/api/v1/knowledge/documents")
                .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of(
                        "docKey", docKey, "title", title, "contentMd", content))));
    }
}
