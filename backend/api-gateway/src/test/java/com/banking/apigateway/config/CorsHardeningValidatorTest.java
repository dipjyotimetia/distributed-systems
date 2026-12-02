package com.banking.apigateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CorsHardeningValidatorTest {

    private static Map<String, CorsConfiguration> config(boolean credentials, List<String> origins, List<String> patterns) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowCredentials(credentials);
        cors.setAllowedOrigins(origins);
        cors.setAllowedOriginPatterns(patterns);
        return Map.of("/**", cors);
    }

    @Test
    void explicitOriginsWithCredentialsAreAccepted() {
        assertDoesNotThrow(() -> CorsHardeningValidator.validate(
                config(true, List.of("https://app.example.com", "http://localhost:3000"), null)));
    }

    @Test
    void wildcardOriginWithCredentialsIsRefused() {
        assertThrows(IllegalStateException.class,
                () -> CorsHardeningValidator.validate(config(true, List.of("*"), null)));
    }

    @Test
    void wildcardPatternWithCredentialsIsRefused() {
        assertThrows(IllegalStateException.class,
                () -> CorsHardeningValidator.validate(config(true, null, List.of("https://*.example.com"))));
    }

    @Test
    void credentialsWithoutAnyOriginIsRefused() {
        assertThrows(IllegalStateException.class,
                () -> CorsHardeningValidator.validate(config(true, null, null)));
    }

    @Test
    void aWildcardWithoutCredentialsIsLeftAlone() {
        assertDoesNotThrow(() -> CorsHardeningValidator.validate(config(false, List.of("*"), null)));
    }
}
