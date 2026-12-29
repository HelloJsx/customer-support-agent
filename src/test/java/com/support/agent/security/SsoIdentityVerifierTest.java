package com.support.agent.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.support.agent.model.entity.Customer;
import com.support.agent.model.entity.CustomerIdentityBinding;
import com.support.agent.repository.CustomerIdentityBindingRepository;
import com.support.agent.repository.CustomerRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

@ExtendWith(MockitoExtension.class)
class SsoIdentityVerifierTest {

    @Mock
    private CustomerRepository customerRepository;
    @Mock
    private CustomerIdentityBindingRepository bindingRepository;

    private SecurityProperties properties() {
        SecurityProperties properties = new SecurityProperties();
        SecurityProperties.Sso sso = properties.getSso();
        sso.setIssuerUri("https://sso.example.com");
        sso.setCustomerAudience("customer-api");
        sso.setStaffAudience("staff-api");
        sso.setCustomerNoClaim("customer_no");
        sso.setStaffRolesClaim("groups");
        sso.setStaffUsernameClaim("preferred_username");
        sso.setProvider("corp-sso");
        sso.getStaffRoleMapping().put("support_agents", "AGENT");
        sso.getStaffRoleMapping().put("platform_admins", "ADMIN");
        return properties;
    }

    private Jwt jwt(String subject, List<String> audience, java.util.Map<String, Object> claims) {
        Jwt.Builder builder = Jwt.withTokenValue("external-token")
                .header("alg", "RS256")
                .subject(subject)
                .audience(audience)
                .issuedAt(java.time.Instant.now())
                .expiresAt(java.time.Instant.now().plusSeconds(300));
        claims.forEach(builder::claim);
        return builder.build();
    }

    @Test
    void customerTokenUsesConfiguredCustomerNoClaim() {
        Customer customer = new Customer();
        customer.setCustomerNo("CUST-001");
        when(customerRepository.findByCustomerNo("CUST-001")).thenReturn(Optional.of(customer));
        JwtDecoder decoder = token -> jwt("sso-user-1", List.of("customer-api"),
                java.util.Map.of("customer_no", "CUST-001"));
        SsoCustomerTokenVerifier verifier = new SsoCustomerTokenVerifier(
                decoder, properties(), customerRepository, bindingRepository);

        AuthPrincipal principal = verifier.verify("external-token").orElseThrow();

        assertThat(principal.clientType()).isEqualTo(ClientType.CUSTOMER);
        assertThat(principal.customerNo()).isEqualTo("CUST-001");
        assertThat(principal.roles()).containsExactly("CUSTOMER");
    }

    @Test
    void customerTokenFallsBackToSubjectBindingAndRejectsUnknownCustomerOrAudience() {
        SecurityProperties properties = properties();
        CustomerIdentityBinding binding = new CustomerIdentityBinding();
        binding.setProvider("corp-sso");
        binding.setSubject("sso-subject-9");
        binding.setCustomerNo("CUST-002");
        when(bindingRepository.findByProviderAndSubject("corp-sso", "sso-subject-9"))
                .thenReturn(Optional.of(binding));
        Customer customer = new Customer();
        customer.setCustomerNo("CUST-002");
        when(customerRepository.findByCustomerNo("CUST-002")).thenReturn(Optional.of(customer));
        JwtDecoder decoder = token -> jwt("sso-subject-9", List.of("customer-api"), java.util.Map.of());
        SsoCustomerTokenVerifier verifier = new SsoCustomerTokenVerifier(
                decoder, properties, customerRepository, bindingRepository);

        assertThat(verifier.verify("external-token").orElseThrow().customerNo()).isEqualTo("CUST-002");

        JwtDecoder wrongAudience = token -> jwt("sso-user-1", List.of("other-api"),
                java.util.Map.of("customer_no", "CUST-002"));
        assertThat(new SsoCustomerTokenVerifier(wrongAudience, properties, customerRepository,
                bindingRepository).verify("external-token")).isEmpty();

        JwtDecoder unknownCustomer = token -> jwt("sso-user-1", List.of("customer-api"),
                java.util.Map.of("customer_no", "CUST-UNKNOWN"));
        when(customerRepository.findByCustomerNo("CUST-UNKNOWN")).thenReturn(Optional.empty());
        assertThat(new SsoCustomerTokenVerifier(unknownCustomer, properties, customerRepository,
                bindingRepository).verify("external-token")).isEmpty();

        JwtDecoder broken = token -> {
            throw new JwtException("bad signature");
        };
        assertThat(new SsoCustomerTokenVerifier(broken, properties, customerRepository,
                bindingRepository).verify("external-token")).isEmpty();
    }

    @Test
    void staffTokenMapsRolesAndRejectsUnknownOrEmptyRoles() {
        SecurityProperties properties = properties();
        JwtDecoder decoder = token -> jwt("sso-staff-1", List.of("staff-api"), java.util.Map.of(
                "preferred_username", "alice",
                "groups", List.of("support_agents", "platform_admins", "guest")));
        SsoStaffTokenVerifier verifier = new SsoStaffTokenVerifier(decoder, properties);

        AuthPrincipal principal = verifier.verify("external-token").orElseThrow();
        assertThat(principal.clientType()).isEqualTo(ClientType.STAFF);
        assertThat(principal.name()).isEqualTo("alice");
        assertThat(principal.roles()).containsExactlyInAnyOrder("AGENT", "ADMIN");
        assertThat(principal.customerNo()).isNull();

        JwtDecoder unknownRoles = token -> jwt("sso-staff-2", List.of("staff-api"), java.util.Map.of(
                "preferred_username", "bob",
                "groups", List.of("guest")));
        assertThat(new SsoStaffTokenVerifier(unknownRoles, properties).verify("external-token")).isEmpty();

        JwtDecoder wrongAudience = token -> jwt("sso-staff-3", List.of("customer-api"), java.util.Map.of(
                "preferred_username", "carol",
                "groups", List.of("support_agents")));
        assertThat(new SsoStaffTokenVerifier(wrongAudience, properties).verify("external-token")).isEmpty();
    }
}
