package com.banking.accountsservice.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityDefaultsTest {
    private static CorsConfiguration cors(String origins) {
        return SecurityConfig.corsConfigurationSource(origins)
                .getCorsConfiguration(new MockHttpServletRequest("GET", "/api/v1/accounts"));
    }

    @Test
    void wildcardOriginWithCredentialsIsRefused() {
        assertThrows(IllegalStateException.class, () -> cors("*"));
        assertThrows(IllegalStateException.class, () -> cors("http://localhost:3000, https://*.example.com"));
    }

    @Test
    void explicitOriginsAreAllowedWithCredentials() {
        CorsConfiguration configuration = cors(" http://localhost:3000 , https://bank.example.com ");
        assertEquals(List.of("http://localhost:3000", "https://bank.example.com"), configuration.getAllowedOrigins());
        assertTrue(configuration.getAllowCredentials());
        assertEquals("http://localhost:3000", configuration.checkOrigin("http://localhost:3000"));
        assertNull(configuration.checkOrigin("https://evil.example.org"));
    }

    @Test
    void noConfiguredOriginsAllowsNoCrossOriginRequests() {
        assertNull(cors("").checkOrigin("http://localhost:3000"));
        assertNull(cors(null).checkOrigin("http://localhost:3000"));
    }

    @Test
    void jwtSecretMustBeAtLeast32Bytes() {
        assertThrows(IllegalStateException.class, () -> JwtTokenUtil.requireStrong(null));
        assertThrows(IllegalStateException.class, () -> JwtTokenUtil.requireStrong(""));
        assertThrows(IllegalStateException.class, () -> JwtTokenUtil.requireStrong("x".repeat(31)));
        assertDoesNotThrow(() -> JwtTokenUtil.requireStrong("x".repeat(32)));
    }
}
