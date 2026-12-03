package com.banking.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MaskingMessageConverterTest {

    private static final String JWT =
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.c2lnbmF0dXJlMTIzNDU2";

    @Test
    void masksEmailAddresses() {
        assertEquals("sent to [REDACTED_EMAIL] and [REDACTED_EMAIL]",
                MaskingMessageConverter.mask("sent to alice@example.com and bob.smith+x@mail.example.co.uk"));
    }

    @Test
    void masksCardNumbersThatPassLuhnAndKeepsTheLastFour() {
        assertEquals("card ****1111 declined", MaskingMessageConverter.mask("card 4111 1111 1111 1111 declined"));
        assertEquals("pan=****0004", MaskingMessageConverter.mask("pan=5500-0000-0000-0004"));
        assertEquals("amex ****0005", MaskingMessageConverter.mask("amex 378282246310005"));
    }

    @Test
    void leavesNumbersThatAreNotCardsAlone() {
        String ordinary = "ts=1700000000000 id=123456789 amount=1234.56 account=42 uuid=550e8400-e29b-41d4-a716-446655440000";
        assertEquals(ordinary, MaskingMessageConverter.mask(ordinary));
        // 16 digits that fail the Luhn check
        assertEquals("ref 4111111111111112", MaskingMessageConverter.mask("ref 4111111111111112"));
    }

    @Test
    void masksJwtsAndBearerTokens() {
        String out = MaskingMessageConverter.mask("jwt " + JWT + " header Authorization: Bearer abcdef0123456789xyz");
        assertFalse(out.contains("eyJ"), out);
        assertFalse(out.contains("abcdef0123456789xyz"), out);
        assertTrue(out.contains("[REDACTED_JWT]"), out);
        assertTrue(out.contains("Bearer [REDACTED]"), out);
    }

    @Test
    void masksSecretKeyValuePairs() {
        assertEquals("login password=[REDACTED] ok", MaskingMessageConverter.mask("login password=hunter2 ok"));
        assertEquals("{\"apiKey\":[REDACTED]}", MaskingMessageConverter.mask("{\"apiKey\":\"sk_live_123\"}"));
        assertEquals("MOVEMENT_SECRET=[REDACTED]", MaskingMessageConverter.mask("MOVEMENT_SECRET=dev-only-key"));
    }

    @Test
    void handlesNullAndEmpty() {
        assertEquals(null, MaskingMessageConverter.mask(null));
        assertEquals("", MaskingMessageConverter.mask(""));
    }

    @Test
    void patternLayoutUsesTheConverterWhenRegisteredAsMsg() {
        LoggerContext context = new LoggerContext();
        PatternLayout layout = new PatternLayout();
        layout.setContext(context);
        layout.getInstanceConverterMap().put("msg", MaskingMessageConverter::new);
        layout.setPattern("%-5level %msg");
        layout.start();
        Logger logger = context.getLogger("test");
        LoggingEvent event = new LoggingEvent(Logger.class.getName(), logger, Level.INFO,
                "customer {} paid with {}", null, new Object[] {"a@b.com", "4111111111111111"});
        assertEquals("INFO  customer [REDACTED_EMAIL] paid with ****1111", layout.doLayout(event));
    }

    @Test
    void everyLogbackConfigRegistersTheConverterForMsg() throws Exception {
        Path root = Path.of("..", "..").normalize();
        for (String file : new String[] {
                "config/logback-spring.xml",
                "backend/transactions-service/src/main/resources/logback-spring.xml",
                "backend/accounts-service/src/main/resources/logback-spring.xml",
                "backend/api-gateway/src/main/resources/logback-spring.xml"}) {
            Path path = root.resolve(file);
            if (!Files.exists(path)) {
                continue; // running from a different working directory
            }
            String xml = Files.readString(path);
            for (String word : new String[] {"m", "msg", "message"}) {
                assertTrue(xml.contains("conversionWord=\"" + word + "\" converterClass=\"com.banking.logging.MaskingMessageConverter\""),
                        file + " must register the masking converter for %" + word);
            }
        }
    }
}
