package com.banking.accountsservice.service;

import com.banking.accountsservice.dto.AccountProductView;
import com.banking.accountsservice.ledger.EodProperties;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Customer-facing account products. Interest and fees are the maps the end-of-day batch posts, not a
 * second table of advertised rates.
 */
@Service
public class AccountProductCatalog {

    private final EodProperties endOfDay;

    public AccountProductCatalog(EodProperties endOfDay) {
        this.endOfDay = endOfDay;
    }

    public List<AccountProductView> list() {
        return List.of(
                product("CHECKING", "Everyday account",
                        "Transaction account for day-to-day deposits and withdrawals."),
                product("SAVINGS", "Savings account",
                        "Deposit account. When a rate is configured, interest accrues daily and is credited at month end."),
                product("CREDIT", "Credit account",
                        "Credit-labelled deposit account. Balances stay non-negative; this product is not a revolving receivable."),
                product("INVESTMENT", "Investment account",
                        "Deposit account for longer-term balances. When a rate is configured, interest accrues daily and is credited at month end.")
        );
    }

    private AccountProductView product(String code, String name, String summary) {
        BigDecimal rate = endOfDay.interestRate(code);
        BigDecimal fee = endOfDay.monthlyFee(code);
        boolean earns = rate.signum() > 0;
        boolean charges = fee.signum() > 0;
        return new AccountProductView(
                code,
                name,
                summary,
                decimal(rate, 4),
                decimal(fee, 2),
                earns ? "MONTH_END" : "NONE",
                charges ? "MONTH_END" : "NONE",
                earns ? "ACT_365F" : "NONE");
    }

    /** At least {@code minScale} places, keeping any extra scale the configuration already has. */
    private static String decimal(BigDecimal value, int minScale) {
        int scale = Math.max(minScale, value.scale());
        return value.setScale(scale, RoundingMode.UNNECESSARY).toPlainString();
    }
}
