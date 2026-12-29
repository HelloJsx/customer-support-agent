package com.support.agent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.security.ClientAuthenticationFilter;
import com.support.agent.security.ClientCredentialRegistry;
import com.support.agent.security.CustomerIdentityVerifier;
import com.support.agent.security.RestAccessDeniedHandler;
import com.support.agent.security.RestAuthenticationEntryPoint;
import com.support.agent.security.SecurityProperties;
import com.support.agent.security.StaffIdentityVerifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityProperties properties,
            ClientCredentialRegistry registry,
            CustomerIdentityVerifier customerIdentityVerifier,
            StaffIdentityVerifier staffIdentityVerifier,
            ObjectMapper objectMapper) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()));

        if (!properties.isEnabled()) {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }

        http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(new RestAuthenticationEntryPoint(objectMapper))
                        .accessDeniedHandler(new RestAccessDeniedHandler(objectMapper)))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**",
                                "/h2-console/**", "/error").permitAll()
                        // Static admin workbench shell; all data APIs remain authenticated.
                        .requestMatchers(HttpMethod.GET, "/admin", "/admin/", "/admin/**").permitAll()
                        // Customer/staff login endpoints (controller decides whether local login is enabled).
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/customer/login", "/api/v1/auth/staff/login")
                        .permitAll()
                        // Approval decision is admin-only; customers may read their own approvals.
                        .requestMatchers(HttpMethod.POST, "/api/v1/approvals/*/decision").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/v1/approvals/my", "/api/v1/approvals/my/**")
                        .hasRole("CUSTOMER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/approvals", "/api/v1/approvals/**")
                        .hasAnyRole("CUSTOMER", "AGENT", "ADMIN", "SERVICE")
                        // Knowledge search requires authentication; reindex is an internal/admin operation.
                        .requestMatchers(HttpMethod.POST, "/api/v1/knowledge/reindex")
                        .hasAnyRole("ADMIN", "SERVICE")
                        // Knowledge document operations: staff can read/preview, only ADMIN can mutate.
                        .requestMatchers(HttpMethod.GET, "/api/v1/knowledge/documents",
                                "/api/v1/knowledge/documents/**")
                        .hasAnyRole("AGENT", "ADMIN", "SERVICE")
                        .requestMatchers(HttpMethod.POST, "/api/v1/knowledge/documents/*/preview")
                        .hasAnyRole("AGENT", "ADMIN", "SERVICE")
                        .requestMatchers(HttpMethod.POST, "/api/v1/knowledge/documents/**")
                        .hasRole("ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/knowledge/documents/**")
                        .hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/knowledge/search").authenticated()
                        // Evaluation runs and failure-sample feedback cases are admin/service operations.
                        .requestMatchers("/api/v1/evaluation/**")
                        .hasAnyRole("ADMIN", "SERVICE")
                        // Customer-facing chat and order lookup.
                        .requestMatchers("/api/v1/chat", "/api/v1/chat/**")
                        .hasAnyRole("CUSTOMER", "AGENT", "ADMIN", "SERVICE")
                        .requestMatchers(HttpMethod.GET, "/api/v1/orders/**", "/api/v1/customers/**")
                        .hasAnyRole("CUSTOMER", "AGENT", "ADMIN", "SERVICE")
                        // Ticket workbench endpoints: staff full access, customers read-only own tickets.
                        .requestMatchers(HttpMethod.GET, "/api/v1/tickets/stats")
                        .hasAnyRole("AGENT", "ADMIN", "SERVICE")
                        .requestMatchers(HttpMethod.GET, "/api/v1/tickets/my", "/api/v1/tickets/my/**")
                        .hasRole("CUSTOMER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/tickets", "/api/v1/tickets/*",
                                "/api/v1/tickets/*/traces")
                        .hasAnyRole("CUSTOMER", "AGENT", "ADMIN", "SERVICE")
                        .requestMatchers("/api/v1/tickets", "/api/v1/tickets/**")
                        .hasAnyRole("AGENT", "ADMIN", "SERVICE")
                        .requestMatchers(HttpMethod.GET, "/api/v1/usage", "/api/v1/usage/**")
                        .hasAnyRole("AGENT", "ADMIN", "SERVICE")
                        .requestMatchers("/actuator/**").hasAnyRole("ADMIN", "SERVICE")
                        .anyRequest().authenticated())
                .addFilterBefore(new ClientAuthenticationFilter(registry, customerIdentityVerifier,
                        staffIdentityVerifier), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
