package com.banking.accountsservice.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An unposted journal entry. Construction enforces the double-entry invariant: at least two lines and
 * debits equal credits in every currency. The database enforces the same rule with a deferred trigger.
 */
public record JournalDraft(UUID operationId, String source, String description, LocalDate businessDate,
                           Long reversesEntryId, List<JournalLine> lines) {
    public JournalDraft {
        if (operationId == null || source == null || source.isBlank() || source.length() > 24 || businessDate == null) {
            throw new IllegalArgumentException("Invalid journal entry header");
        }
        lines = List.copyOf(lines);
        if (lines.size() < 2) {
            throw new JournalImbalanceException("A journal entry needs at least two lines");
        }
        Map<String, BigDecimal> net = new LinkedHashMap<>();
        for (JournalLine line : lines) {
            net.merge(line.currency(), line.signed(), BigDecimal::add);
        }
        net.forEach((currency, value) -> {
            if (value.signum() != 0) {
                throw new JournalImbalanceException("Journal entry is unbalanced in " + currency + " by " + value);
            }
        });
    }

    public JournalDraft(UUID operationId, String source, String description, LocalDate businessDate,
                        List<JournalLine> lines) {
        this(operationId, source, description, businessDate, null, lines);
    }
}
