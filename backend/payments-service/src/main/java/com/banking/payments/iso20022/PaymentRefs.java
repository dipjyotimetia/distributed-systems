package com.banking.payments.iso20022;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * How a payment id travels in ISO 20022 references. EndToEndId is Max35Text, so the 36-character UUID is
 * written as 32 hex digits; the UETR (a UUIDv4) carries it verbatim when the id is a version 4 UUID.
 */
final class PaymentRefs {
    static final Pattern UETR = Pattern.compile("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}");
    private static final Pattern HEX32 = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern CLEARING_REFERENCE = Pattern.compile("[A-Z0-9]{12}");

    private PaymentRefs() {}

    static String endToEndId(UUID paymentId) {
        return paymentId.toString().replace("-", "");
    }

    static boolean hasUetr(UUID paymentId) {
        return UETR.matcher(paymentId.toString()).matches();
    }

    static UUID paymentId(String endToEndId) {
        if (endToEndId == null || !HEX32.matcher(endToEndId).matches()) {
            throw new Iso20022Exception("EndToEndId is not a payment id");
        }
        return UUID.fromString(endToEndId.replaceFirst(
                "([0-9a-f]{8})([0-9a-f]{4})([0-9a-f]{4})([0-9a-f]{4})([0-9a-f]{12})", "$1-$2-$3-$4-$5"));
    }

    static String clearingReference(String value) {
        if (value == null || !CLEARING_REFERENCE.matcher(value).matches()) {
            throw new Iso20022Exception("Invalid clearing reference");
        }
        return value;
    }
}
