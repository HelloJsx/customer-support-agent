package com.support.agent.security;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    private IdentityAuth customerAuth = new IdentityAuth();

    private IdentityAuth staffAuth = new IdentityAuth();

    private Token token = new Token();

    private Sso sso = new Sso();

    /** Demo customer password seeded into local profile only when non-blank. */
    private String demoCustomerPassword;

    /** Demo staff password seeded into local profile only when non-blank. */
    private String demoStaffPassword;

    @Data
    public static class ClientCredential {

        private String name;

        private String key;

        /** Role names without the ROLE_ prefix, e.g. CUSTOMER / AGENT / ADMIN / SERVICE. */
        private List<String> roles = new ArrayList<>();

        /** Bound customer number for CUSTOMER role clients. */
        private String customerNo;
    }

    @Data
    public static class IdentityAuth {

        private IdentityMode mode = IdentityMode.LOCAL;
    }

    public enum IdentityMode {
        LOCAL,
        SSO,
        BOTH;

        public boolean includesLocal() {
            return this == LOCAL || this == BOTH;
        }

        public boolean includesSso() {
            return this == SSO || this == BOTH;
        }
    }

    @Data
    public static class Token {

        private String customerSecret;

        private String staffSecret;

        private Duration customerTtl = Duration.ofHours(2);

        private Duration staffTtl = Duration.ofHours(8);

        private String issuer = "customer-support-agent";
    }

    @Data
    public static class Sso {

        private String issuerUri;

        private String jwksUri;

        private String customerAudience;

        private String staffAudience;

        private String customerNoClaim = "customer_no";

        private String staffRolesClaim = "roles";

        private String staffUsernameClaim = "preferred_username";

        /** Identifier persisted in customer_identity_bindings.provider. */
        private String provider = "sso";

        /** Optional mapping from IdP role/group names to local AGENT/ADMIN roles. */
        private Map<String, String> staffRoleMapping = new HashMap<>();
    }
}
