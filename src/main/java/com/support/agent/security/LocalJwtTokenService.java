package com.support.agent.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.proc.SecurityContext;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Issues and verifies local (self-hosted) HS256 JWTs for customers and staff. Customer and staff
 * tokens use separate secrets and audiences so one token kind can never be accepted as the other.
 * Missing or too-short secrets make the corresponding token kind fail closed.
 */
@Component
public class LocalJwtTokenService {

    public static final String CUSTOMER_AUDIENCE = "customer-api";
    public static final String STAFF_AUDIENCE = "staff-api";
    public static final String ROLES_CLAIM = "roles";
    private static final int MIN_SECRET_BYTES = 32;

    private final TokenCodec customerCodec;
    private final TokenCodec staffCodec;

    public LocalJwtTokenService(SecurityProperties properties) {
        SecurityProperties.Token token = properties.getToken();
        String issuer = StringUtils.hasText(token.getIssuer())
                ? token.getIssuer() : "customer-support-agent";
        this.customerCodec = buildCodec(token.getCustomerSecret(), CUSTOMER_AUDIENCE,
                token.getCustomerTtl(), issuer);
        this.staffCodec = buildCodec(token.getStaffSecret(), STAFF_AUDIENCE,
                token.getStaffTtl(), issuer);
    }

    public boolean customerLoginAvailable() {
        return customerCodec.configured();
    }

    public boolean staffLoginAvailable() {
        return staffCodec.configured();
    }

    public IssuedToken issueCustomerToken(String customerNo, String name) {
        return issue(customerCodec, customerNo, Map.of(
                "name", name == null ? "" : name,
                ROLES_CLAIM, List.of("CUSTOMER")), "未配置客户令牌签名密钥");
    }

    public IssuedToken issueStaffToken(String username, String displayName, String role) {
        if (!StringUtils.hasText(role)) {
            throw new BusinessException(ErrorCode.AUTH_UNAVAILABLE, "员工角色未配置");
        }
        return issue(staffCodec, username, Map.of(
                "name", displayName == null ? username : displayName,
                ROLES_CLAIM, List.of(role)), "未配置员工令牌签名密钥");
    }

    public Optional<Jwt> decodeCustomerToken(String token) {
        Optional<Jwt> jwt = decode(customerCodec, token);
        return jwt.filter(value -> {
            List<String> roles = roles(value).orElse(List.of());
            return roles.size() == 1 && "CUSTOMER".equals(roles.get(0));
        });
    }

    public Optional<Jwt> decodeStaffToken(String token) {
        Optional<Jwt> jwt = decode(staffCodec, token);
        return jwt.filter(value -> {
            List<String> roles = roles(value).orElse(List.of());
            return !roles.isEmpty() && roles.stream().allMatch(LocalJwtTokenService::isStaffRole);
        });
    }

    public static Optional<List<String>> roles(Jwt jwt) {
        Object raw = jwt.getClaims().get(ROLES_CLAIM);
        if (raw instanceof Collection<?> collection) {
            List<String> values = collection.stream()
                    .filter(item -> item != null && StringUtils.hasText(item.toString()))
                    .map(item -> item.toString().trim().toUpperCase(java.util.Locale.ROOT))
                    .toList();
            return values.isEmpty() ? Optional.empty() : Optional.of(values);
        }
        if (raw instanceof String text && StringUtils.hasText(text)) {
            List<String> values = Arrays.stream(text.split("[,\\s]+"))
                    .filter(StringUtils::hasText)
                    .map(item -> item.trim().toUpperCase(java.util.Locale.ROOT))
                    .toList();
            return values.isEmpty() ? Optional.empty() : Optional.of(values);
        }
        return Optional.empty();
    }

    public static boolean isStaffRole(String role) {
        return "AGENT".equals(role) || "ADMIN".equals(role);
    }

    private IssuedToken issue(TokenCodec codec, String subject, Map<String, Object> extraClaims,
                              String notConfiguredMessage) {
        if (!codec.configured()) {
            throw new BusinessException(ErrorCode.AUTH_UNAVAILABLE, notConfiguredMessage);
        }
        Instant now = Instant.now();
        Instant expiresAt = now.plus(codec.ttl());
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(codec.issuer())
                .subject(subject)
                .issuedAt(now)
                .expiresAt(expiresAt)
                .audience(List.of(codec.audience()));
        extraClaims.forEach(claims::claim);
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = codec.encoder().encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
        long expiresInSeconds = Math.max(0L, Duration.between(now, expiresAt).getSeconds());
        return new IssuedToken(token, expiresAt, expiresInSeconds);
    }

    private Optional<Jwt> decode(TokenCodec codec, String token) {
        if (!codec.configured() || !StringUtils.hasText(token)) {
            return Optional.empty();
        }
        try {
            Jwt jwt = codec.decoder().decode(token);
            List<String> audience = jwt.getAudience();
            if (audience == null || !audience.contains(codec.audience())) {
                return Optional.empty();
            }
            return Optional.of(jwt);
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private TokenCodec buildCodec(String secret, String audience, Duration ttl, String issuer) {
        if (!StringUtils.hasText(secret) || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            return TokenCodec.unconfigured(audience, ttl, issuer);
        }
        SecretKey key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        JwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<SecurityContext>(key));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
        return new TokenCodec(encoder, decoder, audience, ttl, issuer);
    }

    private record TokenCodec(JwtEncoder encoder, JwtDecoder decoder, String audience,
                              Duration ttl, String issuer) {

        static TokenCodec unconfigured(String audience, Duration ttl, String issuer) {
            return new TokenCodec(null, null, audience, ttl, issuer);
        }

        boolean configured() {
            return encoder != null && decoder != null;
        }
    }
}
