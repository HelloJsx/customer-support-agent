package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "app.refund.outbox.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("local")
class OpenApiContractIntegrationTest {

    private static final Set<String> HTTP_METHODS =
            Set.of("get", "post", "put", "patch", "delete", "options", "head", "trace");

    private static final Map<String, Set<String>> EXPECTED_OPERATIONS = Map.ofEntries(
            Map.entry("/api/v1/auth/customer/login", Set.of("post")),
            Map.entry("/api/v1/auth/staff/login", Set.of("post")),
            Map.entry("/api/v1/auth/staff/me", Set.of("get")),
            Map.entry("/api/v1/chat", Set.of("post")),
            Map.entry("/api/v1/chat/stream", Set.of("post")),
            Map.entry("/api/v1/chat/{conversationId}/messages", Set.of("get")),
            Map.entry("/api/v1/chat/{conversationId}/events", Set.of("get")),
            Map.entry("/api/v1/chat/{conversationId}/memory", Set.of("delete")),
            Map.entry("/api/v1/tickets", Set.of("get", "post")),
            Map.entry("/api/v1/tickets/my", Set.of("get")),
            Map.entry("/api/v1/tickets/stats", Set.of("get")),
            Map.entry("/api/v1/tickets/{ticketNo}", Set.of("get")),
            Map.entry("/api/v1/tickets/my/{ticketNo}", Set.of("get")),
            Map.entry("/api/v1/tickets/{ticketNo}/status", Set.of("patch")),
            Map.entry("/api/v1/tickets/{ticketNo}/traces", Set.of("get")),
            Map.entry("/api/v1/tickets/{ticketNo}/takeover", Set.of("post")),
            Map.entry("/api/v1/tickets/{ticketNo}/messages", Set.of("post")),
            Map.entry("/api/v1/tickets/{ticketNo}/release", Set.of("post")),
            Map.entry("/api/v1/tickets/{ticketNo}/force-release", Set.of("post")),
            Map.entry("/api/v1/orders/{orderNo}", Set.of("get")),
            Map.entry("/api/v1/orders/{orderNo}/logistics", Set.of("get")),
            Map.entry("/api/v1/customers/{customerNo}/orders", Set.of("get")),
            Map.entry("/api/v1/approvals", Set.of("get")),
            Map.entry("/api/v1/approvals/my", Set.of("get")),
            Map.entry("/api/v1/approvals/{approvalNo}", Set.of("get")),
            Map.entry("/api/v1/approvals/my/{approvalNo}", Set.of("get")),
            Map.entry("/api/v1/approvals/{approvalNo}/decision", Set.of("post")),
            Map.entry("/api/v1/knowledge/search", Set.of("post")),
            Map.entry("/api/v1/knowledge/documents", Set.of("get", "post")),
            Map.entry("/api/v1/knowledge/documents/{docKey}", Set.of("get", "put")),
            Map.entry("/api/v1/knowledge/documents/{docKey}/publish", Set.of("post")),
            Map.entry("/api/v1/knowledge/documents/{docKey}/archive", Set.of("post")),
            Map.entry("/api/v1/knowledge/documents/{docKey}/preview", Set.of("post")),
            Map.entry("/api/v1/knowledge/reindex", Set.of("post")),
            Map.entry("/api/v1/operation-logs", Set.of("get")),
            Map.entry("/api/v1/evaluation/run", Set.of("post")),
            Map.entry("/api/v1/evaluation/cases", Set.of("get")),
            Map.entry("/api/v1/evaluation/cases/from-ticket/{ticketNo}", Set.of("post")),
            Map.entry("/api/v1/evaluation/cases/from-conversation/{conversationId}", Set.of("post")),
            Map.entry("/api/v1/evaluation/cases/{caseId}", Set.of("delete")),
            Map.entry("/api/v1/usage/summary", Set.of("get")));

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void openApiDocumentCoversAllEndpointsAndSecuritySchemes() throws Exception {
        JsonNode doc = fetchOpenApi();

        JsonNode schemes = doc.path("components").path("securitySchemes");
        assertThat(schemes.has("apiKey")).isTrue();
        assertThat(schemes.has("serviceKey")).isTrue();
        assertThat(schemes.has("bearerAuth")).isTrue();
        assertThat(schemes.path("bearerAuth").path("type").asText()).isEqualTo("http");
        assertThat(schemes.path("bearerAuth").path("scheme").asText()).isEqualTo("bearer");

        JsonNode paths = doc.path("paths");
        int operationCount = 0;
        for (Map.Entry<String, Set<String>> entry : EXPECTED_OPERATIONS.entrySet()) {
            JsonNode pathItem = paths.path(entry.getKey());
            assertThat(pathItem.isMissingNode()).as("path %s", entry.getKey()).isFalse();
            for (String method : entry.getValue()) {
                JsonNode operation = pathItem.path(method);
                assertThat(operation.isMissingNode())
                        .as("operation %s %s", method, entry.getKey()).isFalse();
                assertThat(operation.path("summary").asText())
                        .as("summary for %s %s", method, entry.getKey()).isNotBlank();
                assertThat(operation.path("description").asText())
                        .as("description for %s %s", method, entry.getKey()).isNotBlank();
                operationCount++;
            }
        }
        assertThat(countOperations(paths)).isEqualTo(operationCount).isEqualTo(44);

        for (String loginPath : new String[] {"/api/v1/auth/customer/login", "/api/v1/auth/staff/login"}) {
            JsonNode security = paths.path(loginPath).path("post").path("security");
            assertThat(!security.isArray() || security.isEmpty())
                    .as("login %s should not require inherited security", loginPath).isTrue();
        }

        JsonNode schemas = doc.path("components").path("schemas");
        assertThat(schemas.path("ChatResponse").path("properties").path("conversationId")
                .path("description").asText()).isNotBlank();
        assertThat(schemas.path("ApprovalView").path("properties").path("approvalNo")
                .path("description").asText()).isNotBlank();
        assertThat(schemas.path("ChatMessageRequest").path("properties").path("message")
                .path("description").asText()).isNotBlank();
    }

    private JsonNode fetchOpenApi() throws Exception {
        String content = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(content);
    }

    private int countOperations(JsonNode paths) {
        int count = 0;
        Iterator<Map.Entry<String, JsonNode>> pathFields = paths.fields();
        while (pathFields.hasNext()) {
            JsonNode pathItem = pathFields.next().getValue();
            Iterator<String> fieldNames = pathItem.fieldNames();
            while (fieldNames.hasNext()) {
                if (HTTP_METHODS.contains(fieldNames.next())) {
                    count++;
                }
            }
        }
        return count;
    }
}
