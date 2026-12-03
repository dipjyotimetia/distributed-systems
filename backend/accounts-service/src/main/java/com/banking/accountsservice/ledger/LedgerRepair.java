package com.banking.accountsservice.ledger;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.repository.AccountRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Brings the journal back in line with {@code accounts.balance} for accounts that drifted, for example because
 * a pre-ledger pod kept writing balances during a rolling deploy, or seed data was loaded straight into the
 * table. For each drifting account it posts a GL_CONVERSION top-up against OPENING_BALANCE_EQUITY. Run only on
 * explicit admin request. Idempotent: each account is locked and re-checked, so a second run (or a concurrent
 * one) finds nothing to do.
 */
@Service
public class LedgerRepair {
    public record Repaired(long accountId, String currency, BigDecimal balance, BigDecimal journalBalance,
                           BigDecimal topUp) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AccountRepository accounts;
    private final GeneralLedger ledger;

    public LedgerRepair(JdbcTemplate jdbc, PlatformTransactionManager transactions, AccountRepository accounts,
                        GeneralLedger ledger) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.accounts = accounts;
        this.ledger = ledger;
    }

    public List<Repaired> repair() {
        List<Long> drifting = jdbc.queryForList("""
                SELECT a.id FROM accounts_service.accounts a
                WHERE a.balance <> COALESCE((SELECT SUM(CASE l.side WHEN 'C' THEN l.amount ELSE -l.amount END)
                    FROM accounts_service.journal_lines l WHERE l.customer_account_id = a.id), 0)
                ORDER BY a.id
                """, Long.class);
        return drifting.stream().map(id -> tx.execute(status -> repairLocked(id))).filter(Objects::nonNull).toList();
    }

    private Repaired repairLocked(long id) {
        Account account = accounts.findByIdForUpdate(id).orElse(null);
        if (account == null) {
            return null;
        }
        BigDecimal journal = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE side WHEN 'C' THEN amount ELSE -amount END), 0)
                FROM accounts_service.journal_lines WHERE customer_account_id = ?
                """, BigDecimal.class, id);
        BigDecimal delta = account.getBalance().subtract(journal);
        if (delta.signum() == 0) {
            return null;
        }
        ledger.postSingleLeg(UUID.randomUUID(), "GL_CONVERSION", id, account.getCurrency(), delta,
                GlAccount.OPENING_BALANCE_EQUITY, ledger.businessDate(), "Ledger repair top-up");
        return new Repaired(id, account.getCurrency(), account.getBalance(), journal, delta);
    }
}
