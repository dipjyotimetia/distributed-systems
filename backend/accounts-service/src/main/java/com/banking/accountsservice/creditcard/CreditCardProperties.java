package com.banking.accountsservice.creditcard;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;

/**
 * Terms of a new credit card ({@code credit-card.*}).
 *
 * @param annualRate      purchase rate (0.1999 = 19.99%)
 * @param minLimit        smallest limit offered; an application that cannot afford it is declined
 * @param maxLimit        largest limit offered
 * @param minimumPayment  smallest monthly repayment, unless less is owed
 * @param minimumPercent  monthly repayment as a share of the statement balance, when that is larger
 * @param lateFee         charged when the minimum is not paid by the due date
 * @param daysToPay       days from the statement to its due date
 */
@ConfigurationProperties("credit-card")
public record CreditCardProperties(
        @DefaultValue("0.1999") BigDecimal annualRate,
        @DefaultValue("1000.00") BigDecimal minLimit,
        @DefaultValue("20000.00") BigDecimal maxLimit,
        @DefaultValue("25.00") BigDecimal minimumPayment,
        @DefaultValue("0.02") BigDecimal minimumPercent,
        @DefaultValue("20.00") BigDecimal lateFee,
        @DefaultValue("25") int daysToPay) {

    public CreditCardProperties {
        if (annualRate.signum() <= 0 || annualRate.compareTo(BigDecimal.ONE) > 0 || minLimit.signum() <= 0
                || maxLimit.compareTo(minLimit) < 0 || minimumPayment.signum() < 0 || minimumPercent.signum() < 0
                || minimumPercent.compareTo(BigDecimal.ONE) > 0 || lateFee.signum() < 0 || daysToPay < 1) {
            throw new IllegalArgumentException("Invalid credit-card configuration");
        }
    }
}
