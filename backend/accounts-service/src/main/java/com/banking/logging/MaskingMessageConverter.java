package com.banking.logging;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Logback message converter that masks personal and payment data before a log line is written.
 *
 * <p>Registered in {@code logback-spring.xml} as the {@code m}, {@code msg} and {@code message}
 * conversion words, so every pattern layout that prints {@code %msg} is covered. It masks e-mail
 * addresses, card numbers (a 13-19 digit run is only masked when it passes the Luhn check, which
 * keeps epoch timestamps and ids readable; the last four digits stay, as PCI DSS permits),
 * JWTs, {@code Bearer} tokens, and {@code password}/{@code secret}/{@code token}/{@code apiKey}
 * style {@code key=value} or {@code "key":"value"} pairs.
 *
 * <p>The same class lives, unchanged, in transactions-service, accounts-service and api-gateway
 * (there is no shared Java module): keep the copies identical.
 */
public class MaskingMessageConverter extends MessageConverter {

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern CARD = Pattern.compile("(?<![\\d-])\\d(?:[ -]?\\d){12,18}(?![\\d-])");
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "(?i)([\"']?(?:password|passwd|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|token|cvv|cvc)[\"']?\\s*[:=]\\s*)"
                    + "(\"[^\"]*\"|'[^']*'|[^\\s,;&}\\]]+)");

    @Override
    public String convert(ILoggingEvent event) {
        return mask(super.convert(event));
    }

    public static String mask(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        String out = JWT.matcher(message).replaceAll("[REDACTED_JWT]");
        out = BEARER.matcher(out).replaceAll("Bearer [REDACTED]");
        out = SECRET_PAIR.matcher(out).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + "[REDACTED]"));
        out = EMAIL.matcher(out).replaceAll("[REDACTED_EMAIL]");
        return maskCards(out);
    }

    private static String maskCards(String text) {
        Matcher matcher = CARD.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String digits = matcher.group().replaceAll("[ -]", "");
            String replacement = digits.length() >= 13 && digits.length() <= 19 && luhn(digits)
                    ? "****" + digits.substring(digits.length() - 4)
                    : matcher.group();
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static boolean luhn(String digits) {
        int sum = 0;
        boolean doubleIt = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (doubleIt) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            doubleIt = !doubleIt;
        }
        return sum % 10 == 0;
    }
}
