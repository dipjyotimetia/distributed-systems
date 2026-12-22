package com.banking.transactionsservice.payees;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Optional;

/**
 * @param bankBsb this bank's own BSB, the same value accounts-service shows
 * @param billers the BPAY billers a customer can pay. There is no connection to the BPAY scheme, so the directory
 *                is configuration.
 */
@ConfigurationProperties("transactions.payees")
public record PayeeProperties(String bankBsb, List<Biller> billers) {

    public PayeeProperties {
        billers = billers == null ? List.of() : List.copyOf(billers);
    }

    /** {@code merchantCategory} is the ISO 18245 code the payment is screened and categorised under. */
    public record Biller(String code, String name, String merchantCategory) {}

    public Optional<Biller> biller(String code) {
        return billers.stream().filter(biller -> biller.code().equals(code)).findFirst();
    }
}
