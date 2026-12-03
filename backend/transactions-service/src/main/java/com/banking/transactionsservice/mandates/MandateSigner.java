package com.banking.transactionsservice.mandates;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Signs mandate terms and step-up confirmation tokens with a subkey of {@code MOVEMENT_SECRET}:
 * {@code K = HMAC-SHA256(MOVEMENT_SECRET, "agent-mandate-v1")}. There is no fallback when the secret is missing.
 * Every comparison is constant time.
 */
@Component
public class MandateSigner {
    static final String DOMAIN = "agent-mandate-v1";
    /** Minimum MOVEMENT_SECRET length: the HMAC-SHA256 key should carry at least 256 bits. */
    static final int MIN_SECRET_BYTES = 32;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SecretKeySpec key;

    public MandateSigner(@Value("${movement.secret}") String movementSecret) {
        if (movementSecret == null || movementSecret.isBlank()) {
            throw new IllegalStateException("MOVEMENT_SECRET is required to sign agent mandates");
        }
        byte[] secretBytes = movementSecret.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException("MOVEMENT_SECRET must be at least " + MIN_SECRET_BYTES
                    + " bytes (UTF-8) to sign agent mandates; got " + secretBytes.length);
        }
        this.key = new SecretKeySpec(hmac(new SecretKeySpec(secretBytes, "HmacSHA256"),
                DOMAIN.getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
    }

    public String sign(MandateTerms terms) {
        return HexFormat.of().formatHex(hmac(key, terms.canonical().getBytes(StandardCharsets.UTF_8)));
    }

    /** True when {@code signature} is the signature of exactly these terms. */
    public boolean verify(MandateTerms terms, String signature) {
        if (signature == null) return false;
        byte[] expected = HexFormat.of().formatHex(hmac(key, terms.canonical().getBytes(StandardCharsets.UTF_8)))
                .getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code base64url(payload) + "." + base64url(HMAC(K, payload))}. */
    public String issueConfirmation(UUID mandateId, long userId, long toAccountId, BigDecimal amount, String agentRunId,
                                    Instant expiresAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", 1);
        payload.put("m", mandateId.toString());
        payload.put("u", userId);
        payload.put("to", toAccountId);
        payload.put("a", MandateTerms.scale4(amount));
        payload.put("r", agentRunId);
        payload.put("exp", expiresAt.getEpochSecond());
        byte[] body;
        try {
            body = JSON.writeValueAsBytes(payload);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(body) + "." + encoder.encodeToString(hmac(key, body));
    }

    /**
     * True when the token is genuine, unexpired, and bound to exactly this mandate, customer, payee, amount and run.
     * The signature is checked before the payload is parsed.
     */
    public boolean verifyConfirmation(String token, UUID mandateId, long userId, long toAccountId, BigDecimal amount,
                                      String agentRunId, Instant now) {
        if (token == null) return false;
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.') || dot == token.length() - 1) return false;
        try {
            byte[] body = Base64.getUrlDecoder().decode(token.substring(0, dot));
            byte[] presented = Base64.getUrlDecoder().decode(token.substring(dot + 1));
            if (!MessageDigest.isEqual(hmac(key, body), presented)) return false;
            JsonNode payload = JSON.readTree(body);
            return payload.path("v").asInt() == 1
                    && mandateId.toString().equals(payload.path("m").asText(null))
                    && payload.path("u").isIntegralNumber() && payload.path("u").asLong() == userId
                    && payload.path("to").isIntegralNumber() && payload.path("to").asLong() == toAccountId
                    && MandateTerms.scale4(amount).equals(payload.path("a").asText(null))
                    && agentRunId.equals(payload.path("r").asText(null))
                    && payload.path("exp").isIntegralNumber() && payload.path("exp").asLong() > now.getEpochSecond();
        } catch (IllegalArgumentException | IOException malformed) {
            return false;
        }
    }

    private static byte[] hmac(SecretKeySpec key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
