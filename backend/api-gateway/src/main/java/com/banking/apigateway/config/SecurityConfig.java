package com.banking.apigateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(ServerHttpSecurity http) {
        http
            .csrf(csrf -> csrf.disable())
            // CORS is handled by the gateway's globalcors configuration (application.yml).
            .cors(cors -> cors.disable())
            // Security response headers come from SecurityHeadersWebFilter so they also cover
            // gateway-generated responses and honour X-Forwarded-Proto for HSTS.
            .headers(headers -> headers.disable())
            .authorizeExchange(authz -> authz
                .anyExchange().permitAll()
            );
        
        return http.build();
    }
} 