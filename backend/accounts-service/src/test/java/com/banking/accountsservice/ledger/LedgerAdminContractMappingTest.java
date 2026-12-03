package com.banking.accountsservice.ledger;

import com.banking.accountsservice.contract.model.EodRun;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The admin responses follow contracts/openapi/accounts.yaml: amounts are exact decimal strings. */
class LedgerAdminContractMappingTest {

    @Test
    void runMapsEveryContractField() {
        var started = OffsetDateTime.of(2026, 11, 30, 22, 0, 0, 0, ZoneOffset.UTC);
        var run = new EodService.Run(LocalDate.of(2026, 12, 1), "COMPLETED_WITH_EXCEPTIONS", 12, 2,
                started, started.plusMinutes(1), null, false);

        EodRun mapped = LedgerAdminController.toContract(run);

        assertThat(mapped.getStatus()).isEqualTo(EodRun.StatusEnum.COMPLETED_WITH_EXCEPTIONS);
        assertThat(mapped.getAccountsProcessed()).isEqualTo(12);
        assertThat(mapped.getExceptions()).isEqualTo(2);
        assertThat(mapped.getCompletedAt()).isEqualTo(started.plusMinutes(1));
        assertThat(mapped.getAlreadyCompleted()).isFalse();
    }

    @Test
    void reconciliationAmountsAreExactDecimalStrings() {
        var result = new LedgerReconciliation.Result(Instant.parse("2026-12-01T00:00:00Z"), 3, 1,
                List.of(new LedgerReconciliation.Drift(7, "AUD", new BigDecimal("100.10"), new BigDecimal("1E+2"))),
                List.of(new LedgerReconciliation.TrialBalanceBreak("AUD", new BigDecimal("0.10"))));

        var mapped = LedgerAdminController.toContract(result);

        assertThat(mapped.getConsistent()).isFalse();
        assertThat(mapped.getDrifts().getFirst().getBalance()).isEqualTo("100.10");
        assertThat(mapped.getDrifts().getFirst().getJournalBalance()).isEqualTo("100");
        assertThat(mapped.getTrialBalanceBreaks().getFirst().getDebitsMinusCredits()).isEqualTo("0.10");
        assertThat(mapped.getCheckedAt()).isEqualTo(OffsetDateTime.parse("2026-12-01T00:00:00Z"));
    }

    @Test
    void repairKeepsTheSignOfTheTopUp() {
        var mapped = LedgerAdminController.toContract(new LedgerRepair.Repaired(9, "AUD",
                new BigDecimal("50.00"), new BigDecimal("75.00"), new BigDecimal("-25.00")));

        assertThat(mapped.getTopUp()).isEqualTo("-25.00");
        assertThat(mapped.getJournalBalance()).isEqualTo("75.00");
    }
}
