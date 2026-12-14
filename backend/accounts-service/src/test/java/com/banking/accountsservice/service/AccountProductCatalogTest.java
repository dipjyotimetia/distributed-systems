package com.banking.accountsservice.service;

import com.banking.accountsservice.ledger.EodProperties;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AccountProductCatalogTest {

    @Test
    void ratesAndFeesComeFromTheEndOfDayMaps() {
        var properties = new EodProperties(false, "0 30 23 * * *", ZoneId.of("UTC"), LocalTime.of(23, 0),
                Set.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), List.of(),
                Map.of("SAVINGS", new BigDecimal("0.0250"), "INVESTMENT", new BigDecimal("0.0100")),
                Map.of("CHECKING", new BigDecimal("5.00")), 300);
        var products = new AccountProductCatalog(properties).list();

        assertEquals(List.of("CHECKING", "SAVINGS", "CREDIT", "INVESTMENT"),
                products.stream().map(product -> product.code()).toList());

        var checking = products.get(0);
        assertEquals("0.0000", checking.annualInterestRate());
        assertEquals("5.00", checking.monthlyFee());
        assertEquals("NONE", checking.interestPosting());
        assertEquals("MONTH_END", checking.feePosting());
        assertEquals("NONE", checking.accrualBasis());

        var savings = products.get(1);
        assertEquals("0.0250", savings.annualInterestRate());
        assertEquals("0.00", savings.monthlyFee());
        assertEquals("MONTH_END", savings.interestPosting());
        assertEquals("NONE", savings.feePosting());
        assertEquals("ACT_365F", savings.accrualBasis());

        assertEquals("0.0000", products.get(2).annualInterestRate());
        assertEquals("NONE", products.get(2).interestPosting());
        assertEquals("Credit-labelled deposit account. Balances stay non-negative; this product is not a revolving receivable.",
                products.get(2).summary());
        assertEquals("0.0100", products.get(3).annualInterestRate());
        assertEquals("ACT_365F", products.get(3).accrualBasis());
    }
}
