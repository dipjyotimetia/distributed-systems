package com.banking.payments.sftp;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * SFTP_ENABLED is set in a ConfigMap shared by every payments workload, but only the clearing simulator and the
 * reconciliation job hold the SFTP credentials. The other pods must still start.
 */
class SftpProfileGatingTest {
    /** Strict placeholders, like Spring Boot: a missing SFTP_PASSWORD fails the context instead of staying literal. */
    @Configuration(proxyBeanMethods = false)
    static class Placeholders {
        @Bean
        static PropertySourcesPlaceholderConfigurer placeholders() {
            return new PropertySourcesPlaceholderConfigurer();
        }
    }

    private static AnnotationConfigApplicationContext context(String profile, Map<String, Object> extra, Class<?>... classes) {
        var context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
        if (profile != null) context.getEnvironment().setActiveProfiles(profile);
        var properties = new HashMap<String, Object>(Map.of("sftp.enabled", "true", "SFTP_HOST", "127.0.0.1", "SFTP_USERNAME", "bank"));
        properties.putAll(extra);
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        context.register(Placeholders.class);
        context.register(classes);
        return context;
    }

    @Test
    void theApiAndWorkerProfilesStartWithoutSftpCredentials() {
        for (String profile : new String[] {null, "payment-worker"}) {
            try (var context = context(profile, Map.of(), SftpConfiguration.class, SftpFileExchange.class)) {
                context.refresh();
                assertEquals(0, context.getBeansOfType(SftpFileExchange.class).size(), "profile " + profile);
                assertEquals(0, context.getBeansOfType(SftpInboundProcessor.class).size());
                assertEquals(0, context.getBeansOfType(SftpOutboundSender.class).size());
            }
        }
    }

    @Test
    void clearingAndReconciliationCreateTheExchangeAndNeedThePassword() {
        for (String profile : new String[] {"clearing", "reconciliation"}) {
            try (var context = context(profile, Map.of(), SftpFileExchange.class)) {
                assertThrows(BeanCreationException.class, context::refresh, profile + " must require SFTP_PASSWORD");
            }
            try (var context = context(profile, Map.of("SFTP_PASSWORD", "secret", "SFTP_VERIFY_HOST_KEY", "false"),
                    SftpFileExchange.class)) {
                context.refresh();
                assertEquals(1, context.getBeansOfType(SftpFileExchange.class).size(), "profile " + profile);
            }
        }
    }

    @Test
    void verificationIsOnByDefaultAndNeedsAPinnedFingerprint() {
        try (var context = context("clearing", Map.of("SFTP_PASSWORD", "secret"), SftpFileExchange.class)) {
            assertThrows(BeanCreationException.class, context::refresh, "no fingerprint, verification on by default");
        }
    }
}
