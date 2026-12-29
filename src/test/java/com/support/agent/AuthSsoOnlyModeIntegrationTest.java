package com.support.agent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.support.agent.security.LocalJwtTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "app.refund.outbox.enabled=false",
        "app.security.customer-auth.mode=sso",
        "app.security.staff-auth.mode=sso"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class AuthSsoOnlyModeIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private LocalJwtTokenService localTokens;

    @Test
    void ssoOnlyModeDisablesLocalLoginAndRejectsLocallySignedTokens() throws Exception {
        mockMvc.perform(post("/api/v1/auth/customer/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerNo\":\"CUST-001\",\"password\":\"demo123456\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));
        mockMvc.perform(post("/api/v1/auth/staff/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"staff-agent\",\"password\":\"demo123456\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));

        String locallySigned = localTokens.issueCustomerToken("CUST-001", "张晓明").token();
        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", "Bearer " + locallySigned))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
    }
}
