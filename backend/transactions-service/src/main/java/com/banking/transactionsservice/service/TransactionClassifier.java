package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.CategorySource;
import com.banking.transactionsservice.entity.Transaction.TransactionCategory;
import com.banking.transactionsservice.entity.Transaction.TransactionType;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.regex.Pattern;

/**
 * Assigns a spending category from an optional ISO 18245 merchant category code, a customer override, or the
 * transaction type. The bands are the groupings retail banking uses for those codes (cash, money transfer,
 * utilities, groceries, dining, transport, travel, health, education, insurance, entertainment, shopping).
 * A code outside the bands is {@link TransactionCategory#OTHER}. The idempotency fingerprint does not include
 * this assignment: a replay returns the category stored on the first request.
 */
public final class TransactionClassifier {

    private static final Pattern MCC = Pattern.compile("[0-9]{4}");
    private static final Pattern COUNTERPARTY = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} &.,'/\\-]{0,79}");

    private record Band(int from, int to, TransactionCategory category) {
        boolean contains(int code) {
            return code >= from && code <= to;
        }
    }

    /** First match wins, so a more specific band is listed before a wider one that would also contain it. */
    private static final Band[] BANDS = {
            new Band(6010, 6011, TransactionCategory.CASH),
            new Band(6012, 6012, TransactionCategory.FEES),
            new Band(6050, 6051, TransactionCategory.CASH),
            new Band(4829, 4829, TransactionCategory.TRANSFER),
            new Band(6536, 6538, TransactionCategory.TRANSFER),
            new Band(6540, 6540, TransactionCategory.TRANSFER),
            new Band(4900, 4900, TransactionCategory.UTILITIES),
            new Band(4812, 4899, TransactionCategory.UTILITIES),
            new Band(5411, 5499, TransactionCategory.GROCERIES),
            new Band(5811, 5814, TransactionCategory.DINING),
            new Band(4111, 4131, TransactionCategory.TRANSPORT),
            new Band(4784, 4784, TransactionCategory.TRANSPORT),
            new Band(5541, 5542, TransactionCategory.TRANSPORT),
            new Band(3000, 3299, TransactionCategory.TRAVEL),
            new Band(3351, 3441, TransactionCategory.TRAVEL),
            new Band(3501, 3999, TransactionCategory.TRAVEL),
            new Band(4411, 4411, TransactionCategory.TRAVEL),
            new Band(4511, 4511, TransactionCategory.TRAVEL),
            new Band(4722, 4722, TransactionCategory.TRAVEL),
            new Band(7011, 7011, TransactionCategory.TRAVEL),
            new Band(7512, 7512, TransactionCategory.TRAVEL),
            new Band(5912, 5912, TransactionCategory.HEALTH),
            new Band(742, 742, TransactionCategory.HEALTH),
            new Band(8011, 8099, TransactionCategory.HEALTH),
            new Band(8211, 8299, TransactionCategory.EDUCATION),
            new Band(6300, 6399, TransactionCategory.INSURANCE),
            new Band(7800, 7999, TransactionCategory.ENTERTAINMENT),
            new Band(5200, 5399, TransactionCategory.SHOPPING),
            new Band(5600, 5699, TransactionCategory.SHOPPING),
            new Band(5700, 5735, TransactionCategory.SHOPPING),
            new Band(5900, 5999, TransactionCategory.SHOPPING),
    };

    private TransactionClassifier() {}

    public static TransactionCategory fallback(TransactionType type) {
        return switch (type) {
            case DEPOSIT -> TransactionCategory.INCOME;
            case WITHDRAWAL -> TransactionCategory.CASH;
            case TRANSFER -> TransactionCategory.TRANSFER;
        };
    }

    public static TransactionCategory parseCategory(String category) {
        if (category == null || category.isBlank()) {
            throw invalid("category is required");
        }
        try {
            return TransactionCategory.valueOf(category.trim());
        } catch (IllegalArgumentException invalid) {
            throw invalid("Invalid transaction category");
        }
    }

    /**
     * Records the assignment on {@code draft}. A customer-supplied category wins over the merchant code.
     * The merchant code is stored only when the caller sent one; the fraud default is not written onto the row.
     */
    public static void apply(Transaction draft, String merchantCategoryCode, String category, String counterpartyName) {
        String mcc = normalizeMcc(merchantCategoryCode);
        String counterparty = normalizeCounterparty(counterpartyName);
        boolean customer = category != null && !category.isBlank();
        draft.setCategory(customer ? parseCategory(category) : fromMerchantOrType(draft.getType(), mcc));
        draft.setCategorySource(customer ? CategorySource.CUSTOMER : CategorySource.SYSTEM);
        draft.setMerchantCategoryCode(mcc);
        draft.setCounterpartyName(counterparty);
    }

    public static TransactionCategory fromMerchantOrType(TransactionType type, String merchantCategoryCode) {
        if (merchantCategoryCode == null) {
            return fallback(type);
        }
        int code = Integer.parseInt(merchantCategoryCode);
        for (Band band : BANDS) {
            if (band.contains(code)) {
                return band.category();
            }
        }
        return TransactionCategory.OTHER;
    }

    private static String normalizeMcc(String merchantCategoryCode) {
        if (merchantCategoryCode == null || merchantCategoryCode.isBlank()) {
            return null;
        }
        if (!MCC.matcher(merchantCategoryCode).matches()) {
            throw invalid("merchantCategoryCode must be four digits");
        }
        return merchantCategoryCode;
    }

    private static String normalizeCounterparty(String counterpartyName) {
        if (counterpartyName == null || counterpartyName.isBlank()) {
            return null;
        }
        String trimmed = counterpartyName.trim();
        if (!COUNTERPARTY.matcher(trimmed).matches()) {
            throw invalid("Invalid counterparty name");
        }
        return trimmed;
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
