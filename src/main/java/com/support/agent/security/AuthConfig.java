package com.support.agent.security;

import com.support.agent.repository.CustomerIdentityBindingRepository;
import com.support.agent.repository.CustomerRepository;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.util.StringUtils;

/**
 * Authentication wiring that must also exist outside servlet web contexts (service tests and
 * background jobs boot with {@code webEnvironment = NONE}, but DataSeeder still needs a
 * PasswordEncoder and the auth services still need verifiers).
 */
@Configuration
public class AuthConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public CustomerIdentityVerifier customerIdentityVerifier(
            SecurityProperties properties,
            LocalJwtTokenService tokens,
            CustomerRepository customerRepository,
            CustomerIdentityBindingRepository bindingRepository) {
        List<CustomerIdentityVerifier> verifiers = new ArrayList<>();
        SecurityProperties.IdentityMode mode = modeOrDefault(properties.getCustomerAuth().getMode());
        if (mode.includesLocal()) {
            verifiers.add(new LocalCustomerTokenVerifier(tokens));
        }
        if (mode.includesSso()) {
            verifiers.add(new SsoCustomerTokenVerifier(buildSsoDecoder(properties), properties,
                    customerRepository, bindingRepository));
        }
        return new CompositeCustomerIdentityVerifier(verifiers);
    }

    @Bean
    public StaffIdentityVerifier staffIdentityVerifier(
            SecurityProperties properties,
            LocalJwtTokenService tokens) {
        List<StaffIdentityVerifier> verifiers = new ArrayList<>();
        SecurityProperties.IdentityMode mode = modeOrDefault(properties.getStaffAuth().getMode());
        if (mode.includesLocal()) {
            verifiers.add(new LocalStaffTokenVerifier(tokens));
        }
        if (mode.includesSso()) {
            verifiers.add(new SsoStaffTokenVerifier(buildSsoDecoder(properties), properties));
        }
        return new CompositeStaffIdentityVerifier(verifiers);
    }

    private SecurityProperties.IdentityMode modeOrDefault(SecurityProperties.IdentityMode mode) {
        return mode == null ? SecurityProperties.IdentityMode.LOCAL : mode;
    }

    private JwtDecoder buildSsoDecoder(SecurityProperties properties) {
        SecurityProperties.Sso sso = properties.getSso();
        String issuerUri = sso.getIssuerUri();
        String jwksUri = sso.getJwksUri();
        if (!StringUtils.hasText(issuerUri) && !StringUtils.hasText(jwksUri)) {
            return null;
        }
        try {
            NimbusJwtDecoder decoder = StringUtils.hasText(jwksUri)
                    ? NimbusJwtDecoder.withJwkSetUri(jwksUri.trim()).build()
                    : NimbusJwtDecoder.withIssuerLocation(issuerUri.trim()).build();
            decoder.setJwtValidator(StringUtils.hasText(issuerUri)
                    ? JwtValidators.createDefaultWithIssuer(issuerUri.trim())
                    : JwtValidators.createDefault());
            return decoder;
        } catch (RuntimeException ex) {
            // Misconfigured or unreachable SSO metadata must fail closed, not break app startup.
            return null;
        }
    }
}
