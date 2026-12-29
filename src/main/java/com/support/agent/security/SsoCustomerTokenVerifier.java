package com.support.agent.security;

import com.support.agent.model.entity.CustomerIdentityBinding;
import com.support.agent.repository.CustomerIdentityBindingRepository;
import com.support.agent.repository.CustomerRepository;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.util.StringUtils;

/**
 * Verifies a customer token issued by an external SSO/OIDC provider. The local customer number is
 * taken from a configured claim or, when absent, from the provider+subject binding table. The
 * customer must exist locally; unknown customers are rejected (fail-closed).
 */
@RequiredArgsConstructor
public class SsoCustomerTokenVerifier implements CustomerIdentityVerifier {

    private final JwtDecoder decoder;
    private final SecurityProperties properties;
    private final CustomerRepository customerRepository;
    private final CustomerIdentityBindingRepository bindingRepository;

    @Override
    public Optional<AuthPrincipal> verify(String token) {
        if (decoder == null || !StringUtils.hasText(token)) {
            return Optional.empty();
        }
        String expectedAudience = properties.getSso().getCustomerAudience();
        if (!StringUtils.hasText(expectedAudience)) {
            return Optional.empty();
        }
        try {
            Jwt jwt = decoder.decode(token);
            if (jwt.getAudience() == null || !jwt.getAudience().contains(expectedAudience)) {
                return Optional.empty();
            }
            String customerNo = customerNoFromClaims(jwt);
            if (!StringUtils.hasText(customerNo) || customerRepository.findByCustomerNo(customerNo).isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new AuthPrincipal(customerNo, ClientType.CUSTOMER, customerNo,
                    Set.of("CUSTOMER")));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private String customerNoFromClaims(Jwt jwt) {
        String claim = jwt.getClaimAsString(properties.getSso().getCustomerNoClaim());
        if (StringUtils.hasText(claim)) {
            return claim.trim();
        }
        String subject = jwt.getSubject();
        if (!StringUtils.hasText(subject)) {
            return null;
        }
        return bindingRepository.findByProviderAndSubject(properties.getSso().getProvider(), subject)
                .map(CustomerIdentityBinding::getCustomerNo)
                .orElse(null);
    }
}
