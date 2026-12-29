package com.support.agent.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.proc.SecurityContext;
import com.support.agent.common.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

class AuthTokenServiceTest {

    private LocalJwtTokenService service(String customerSecret, String staffSecret) {
        SecurityProperties properties = new SecurityProperties();
        properties.getToken().setCustomerSecret(customerSecret);
        properties.getToken().setStaffSecret(staffSecret);
        return new LocalJwtTokenService(properties);
    }

    @Test
    void issuesAndVerifiesCustomerAndStaffTokensSeparately() {
        LocalJwtTokenService service = service("customer-secret-for-tests-0123456789abcdef",
                "staff-secret-for-tests-0123456789abcdef");

        IssuedToken customer = service.issueCustomerToken("CUST-001", "张晓明");
        IssuedToken staff = service.issueStaffToken("staff-agent", "客服专员", "AGENT");

        Jwt customerJwt = service.decodeCustomerToken(customer.token()).orElseThrow();
        assertThat(customerJwt.getSubject()).isEqualTo("CUST-001");
        assertThat(customerJwt.getClaimAsString("name")).isEqualTo("张晓明");
        assertThat(LocalJwtTokenService.roles(customerJwt)).contains(List.of("CUSTOMER"));
        assertThat(customerJwt.getAudience()).contains(LocalJwtTokenService.CUSTOMER_AUDIENCE);

        Jwt staffJwt = service.decodeStaffToken(staff.token()).orElseThrow();
        assertThat(staffJwt.getSubject()).isEqualTo("staff-agent");
        assertThat(LocalJwtTokenService.roles(staffJwt)).contains(List.of("AGENT"));
        assertThat(staffJwt.getAudience()).contains(LocalJwtTokenService.STAFF_AUDIENCE);

        // Customer and staff token kinds are not interchangeable.
        assertThat(service.decodeStaffToken(customer.token())).isEmpty();
        assertThat(service.decodeCustomerToken(staff.token())).isEmpty();
    }

    @Test
    void rejectsTamperedExpiredAndWrongRoleTokens() {
        LocalJwtTokenService service = service("customer-secret-for-tests-0123456789abcdef",
                "staff-secret-for-tests-0123456789abcdef");
        String token = service.issueCustomerToken("CUST-001", "张晓明").token();
        int payloadIndex = token.indexOf('.') + 2;
        char replacement = token.charAt(payloadIndex) == 'A' ? 'B' : 'A';
        String tampered = token.substring(0, payloadIndex) + replacement + token.substring(payloadIndex + 1);

        assertThat(service.decodeCustomerToken(tampered)).isEmpty();

        String customerSecret = "customer-secret-for-tests-0123456789abcdef";
        SecretKey signingKey = new SecretKeySpec(customerSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        NimbusJwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<SecurityContext>(signingKey));
        Instant now = Instant.now();
        JwtClaimsSet expiredClaims = JwtClaimsSet.builder()
                .issuer("customer-support-agent")
                .subject("CUST-001")
                .issuedAt(now.minusSeconds(7200))
                .expiresAt(now.minusSeconds(3600))
                .audience(List.of(LocalJwtTokenService.CUSTOMER_AUDIENCE))
                .claim(LocalJwtTokenService.ROLES_CLAIM, List.of("CUSTOMER"))
                .build();
        String expired = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), expiredClaims)).getTokenValue();
        assertThat(service.decodeCustomerToken(expired)).isEmpty();

        String wrongRole = service.issueStaffToken("staff-agent", "客服专员", "CUSTOMER").token();
        assertThat(service.decodeStaffToken(wrongRole)).isEmpty();
    }

    @Test
    void missingOrShortSecretsFailClosed() {
        LocalJwtTokenService service = service("", "too-short");

        assertThat(service.customerLoginAvailable()).isFalse();
        assertThat(service.staffLoginAvailable()).isFalse();
        assertThatThrownBy(() -> service.issueCustomerToken("CUST-001", "张晓明"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.issueStaffToken("staff-agent", "客服专员", "AGENT"))
                .isInstanceOf(BusinessException.class);
        assertThat(service.decodeCustomerToken("anything")).isEmpty();
        assertThat(service.decodeStaffToken("anything")).isEmpty();
    }
}
