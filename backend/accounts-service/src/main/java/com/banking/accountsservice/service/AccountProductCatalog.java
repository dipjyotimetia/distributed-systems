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
                        "For everyday spending, bills and getting paid."),
                product("SAVINGS", "Savings account",
                        "For money you are setting aside."),
                product("CREDIT", "Credit account",
                        "For card spending from your own money. To borrow, apply for a credit card instead."),
                product("INVESTMENT", "Investment account",
                        "For money you plan to leave for longer.")
        );
    }

    /** The name customers see for an account type, or the type itself for one that is no longer offered. */
    public String name(String code) {
        return list().stream().filter(product -> product.code().equals(code)).map(AccountProductView::name)
                .findFirst().orElse(code);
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
