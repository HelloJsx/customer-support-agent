package com.support.agent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Shared login helpers for web-layer tests. Tokens are obtained through the real login endpoints
 * and cached per test JVM (local profile secrets are deterministic).
 */
public final class AuthTestSupport {

    public static final String DEMO_PASSWORD = "demo123456";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, String> TOKENS = new ConcurrentHashMap<>();

    private AuthTestSupport() {
    }

    public static String customerToken(MockMvc mockMvc, String customerNo) throws Exception {
        return TOKENS.computeIfAbsent("customer:" + customerNo, key -> {
            try {
                return login(mockMvc, "/api/v1/auth/customer/login",
                        Map.of("customerNo", customerNo, "password", DEMO_PASSWORD));
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
    }

    public static String agentToken(MockMvc mockMvc) throws Exception {
        return staffToken(mockMvc, "staff-agent");
    }

    public static String adminToken(MockMvc mockMvc) throws Exception {
        return staffToken(mockMvc, "staff-admin");
    }

    public static String staffToken(MockMvc mockMvc, String username) throws Exception {
        return TOKENS.computeIfAbsent("staff:" + username, key -> {
            try {
                return login(mockMvc, "/api/v1/auth/staff/login",
                        Map.of("username", username, "password", DEMO_PASSWORD));
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
    }

    public static String bearer(String token) {
        return "Bearer " + token;
    }

    public static String customerAuthorization(MockMvc mockMvc, String customerNo) throws Exception {
        return bearer(customerToken(mockMvc, customerNo));
    }

    public static String agentAuthorization(MockMvc mockMvc) throws Exception {
        return bearer(agentToken(mockMvc));
    }

    public static String adminAuthorization(MockMvc mockMvc) throws Exception {
        return bearer(adminToken(mockMvc));
    }

    private static String login(MockMvc mockMvc, String path, Map<String, String> payload) throws Exception {
        String body = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return MAPPER.readTree(body).path("data").path("accessToken").asText();
    }
}
