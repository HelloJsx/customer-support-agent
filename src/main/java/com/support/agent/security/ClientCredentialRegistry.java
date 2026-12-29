package com.support.agent.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Resolves presented API/service keys against configured credentials using constant-time comparison.
 */
@Component
@RequiredArgsConstructor
public class ClientCredentialRegistry {

    private final SecurityProperties properties;

    public Optional<SecurityProperties.ClientCredential> findApiClient(String presentedKey) {
        return find(properties.getApiClients(), presentedKey)
                .filter(credential -> !hasCustomerRole(credential));
    }

    public Optional<SecurityProperties.ClientCredential> findServiceClient(String presentedKey) {
        return find(properties.getServiceClients(), presentedKey);
    }

    private boolean hasCustomerRole(SecurityProperties.ClientCredential credential) {
        if (credential.getRoles() == null) {
            return false;
        }
        return credential.getRoles().stream()
                .filter(StringUtils::hasText)
                .map(role -> role.trim().toUpperCase(java.util.Locale.ROOT))
                .map(role -> role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role)
                .anyMatch("CUSTOMER"::equals);
    }

    private Optional<SecurityProperties.ClientCredential> find(
            List<SecurityProperties.ClientCredential> clients, String presentedKey) {
        if (!StringUtils.hasText(presentedKey) || clients == null) {
            return Optional.empty();
        }
        byte[] presented = presentedKey.getBytes(StandardCharsets.UTF_8);
        SecurityProperties.ClientCredential matched = null;
        for (SecurityProperties.ClientCredential client : clients) {
            if (client == null || !StringUtils.hasText(client.getName()) || !StringUtils.hasText(client.getKey())) {
                continue;
            }
            byte[] expected = client.getKey().getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(expected, presented) && matched == null) {
                matched = client;
            }
        }
        return Optional.ofNullable(matched);
    }
}
