package com.banking.apigateway.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;
import java.util.Map;

/**
 * Fails startup when a CORS configuration would let any site make credentialed requests:
 * a wildcard (or pattern) origin together with allowCredentials, or a configuration that
 * allows credentials but names no origin at all. Origins come from CORS_ALLOWED_ORIGINS.
 */
@Component
public class CorsHardeningValidator implements InitializingBean {

    private final GlobalCorsProperties properties;

    public CorsHardeningValidator(GlobalCorsProperties properties) {
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        validate(properties.getCorsConfigurations());
    }

    static void validate(Map<String, CorsConfiguration> configurations) {
        configurations.forEach((path, config) -> {
            if (!Boolean.TRUE.equals(config.getAllowCredentials())) {
                return;
            }
            List<String> origins = config.getAllowedOrigins();
            List<String> patterns = config.getAllowedOriginPatterns();
            if (isEmpty(origins) && isEmpty(patterns)) {
                throw new IllegalStateException("CORS for " + path + " allows credentials but lists no allowed origin");
            }
            for (String origin : concat(origins, patterns)) {
                if (origin.contains("*")) {
                    throw new IllegalStateException("CORS for " + path + " allows credentials, so origin '"
                            + origin + "' must be an explicit origin, not a wildcard (set CORS_ALLOWED_ORIGINS)");
                }
            }
        });
    }

    private static boolean isEmpty(List<String> values) {
        return values == null || values.isEmpty();
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> all = new java.util.ArrayList<>();
        if (a != null) all.addAll(a);
        if (b != null) all.addAll(b);
        return all;
    }
}
