package com.banking.transactionsservice.service;

import com.banking.transactionsservice.dto.SpendingBreakdown;
import com.banking.transactionsservice.dto.SpendingBucket;
import com.banking.transactionsservice.entity.Transaction.TransactionCategory;
import com.banking.transactionsservice.entity.Transaction.TransactionType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/** Folds completed movements into spending, income, and internal-transfer buckets. Amounts stay per currency. */
public final class SpendingReport {

    public record Row(TransactionCategory category, String currency, TransactionType type, long count, BigDecimal amount) {}

    private SpendingReport() {}

    public static SpendingBreakdown assemble(List<Row> rows, String defaultCurrency, LocalDate start, LocalDate end) {
        var spending = new TreeMap<Key, Accumulator>();
        var income = new TreeMap<Key, Accumulator>();
        var internal = new TreeMap<Key, Accumulator>();
        for (Row row : rows) {
            if (row.type() == null) {
                continue;
            }
            TransactionCategory category = row.category() == null
                    ? TransactionClassifier.fallback(row.type()) : row.category();
            String currency = row.currency() == null || row.currency().isBlank() ? defaultCurrency : row.currency();
            var bucket = switch (row.type()) {
                case WITHDRAWAL -> spending;
                case DEPOSIT -> income;
                case TRANSFER -> internal;
            };
            BigDecimal amount = row.amount() == null ? BigDecimal.ZERO : row.amount();
            bucket.merge(new Key(category, currency), new Accumulator(row.count(), amount), Accumulator::plus);
        }
        return new SpendingBreakdown(start, end, buckets(spending), buckets(income), buckets(internal));
    }

    private static List<SpendingBucket> buckets(TreeMap<Key, Accumulator> groups) {
        var result = new ArrayList<SpendingBucket>(groups.size());
        groups.forEach((key, total) -> result.add(new SpendingBucket(
                key.category().name(), key.currency(), total.count,
                total.amount.setScale(2, RoundingMode.HALF_UP).toPlainString())));
        return List.copyOf(result);
    }

    private record Key(TransactionCategory category, String currency) implements Comparable<Key> {
        private static final Comparator<Key> ORDER = Comparator
                .comparing((Key key) -> key.category().name())
                .thenComparing(Key::currency);

        @Override
        public int compareTo(Key other) {
            return ORDER.compare(this, other);
        }
    }

    private record Accumulator(long count, BigDecimal amount) {
        Accumulator plus(Accumulator other) {
            return new Accumulator(count + other.count, amount.add(other.amount));
        }
    }
}
