package com.support.agent.security;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.security")
public class SecurityProperties {

    /** When false all endpoints are opened without authentication (local debugging only). */
    private boolean enabled = true;

    /** Credentials used by external API clients (X-API-Key or Authorization: Bearer). */
    private List<ClientCredential> apiClients = new ArrayList<>();

    /** Credentials used by internal services (X-Service-Key). */
    private List<ClientCredential> serviceClients = new ArrayList<>();

    @Data
    public static class ClientCredential {

        private String name;

        private String key;

        /** Role names without the ROLE_ prefix, e.g. CUSTOMER / AGENT / ADMIN / SERVICE. */
        private List<String> roles = new ArrayList<>();

        /** Bound customer number for CUSTOMER role clients. */
        private String customerNo;
    }
}
