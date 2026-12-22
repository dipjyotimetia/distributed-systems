package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.PaymentRail;

/** The line each account's statement shows for a movement. Null leaves the ledger's own wording. */
final class Narratives {
    /** The ledger's limit (contracts/proto/ledger/ledger.proto). */
    private static final int MAX = 140;

    private Narratives() {}

    static String from(Transaction transaction) {
        if (transaction.getFromAccountId() == null) return null;
        if (transaction.getPaymentRail() == null) return clean(transaction.getDescription());
        if (transaction.getPaymentRail() == PaymentRail.BPAY) {
            return clean("BPAY " + transaction.getCounterpartyName() + " " + transaction.getPayeeDestination());
        }
        return clean("Payment to " + transaction.getCounterpartyName() + reference(transaction));
    }

    static String to(Transaction transaction) {
        if (transaction.getPayeeAccountId() != null) {
            return clean("Payment from " + transaction.getPayerName() + reference(transaction));
        }
        return transaction.getToAccountId() == null ? null : clean(transaction.getDescription());
    }

    private static String reference(Transaction transaction) {
        return transaction.getDescription() == null ? "" : " " + transaction.getDescription();
    }

    private static String clean(String text) {
        if (text == null) return null;
        String line = text.replaceAll("\\p{Cntrl}+", " ").strip();
        if (line.length() > MAX) {
            line = line.substring(0, Character.isHighSurrogate(line.charAt(MAX - 1)) ? MAX - 1 : MAX).strip();
        }
        return line.isEmpty() ? null : line;
    }
}
