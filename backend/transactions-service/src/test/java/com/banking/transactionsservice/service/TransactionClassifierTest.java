package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction.TransactionCategory;
import com.banking.transactionsservice.entity.Transaction.TransactionType;
import com.banking.transactionsservice.entity.Transaction;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TransactionClassifierTest {

    @Test
    void typeDefaultsApplyWhenNoMerchantCodeWasSent() {
        assertEquals(TransactionCategory.INCOME, TransactionClassifier.fallback(TransactionType.DEPOSIT));
        assertEquals(TransactionCategory.CASH, TransactionClassifier.fallback(TransactionType.WITHDRAWAL));
        assertEquals(TransactionCategory.TRANSFER, TransactionClassifier.fallback(TransactionType.TRANSFER));
    }

    @Test
    void merchantBandsAreSpecificBeforeTheWiderShoppingRange() {
        assertEquals(TransactionCategory.GROCERIES, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "5411"));
        assertEquals(TransactionCategory.DINING, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "5812"));
        assertEquals(TransactionCategory.CASH, TransactionClassifier.fromMerchantOrType(TransactionType.DEPOSIT, "6011"));
        assertEquals(TransactionCategory.TRANSFER, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "4829"));
        assertEquals(TransactionCategory.UTILITIES, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "4900"));
        assertEquals(TransactionCategory.UTILITIES, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "4814"));
        assertEquals(TransactionCategory.TRANSPORT, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "4121"));
        assertEquals(TransactionCategory.TRAVEL, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "3001"));
        assertEquals(TransactionCategory.HEALTH, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "0742"));
        assertEquals(TransactionCategory.HEALTH, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "5912"));
        assertEquals(TransactionCategory.SHOPPING, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "5942"));
        assertEquals(TransactionCategory.ENTERTAINMENT, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "7832"));
        assertEquals(TransactionCategory.EDUCATION, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "8211"));
        assertEquals(TransactionCategory.INSURANCE, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "6300"));
        assertEquals(TransactionCategory.FEES, TransactionClassifier.fromMerchantOrType(TransactionType.WITHDRAWAL, "6012"));
        assertEquals(TransactionCategory.OTHER, TransactionClassifier.fromMerchantOrType(TransactionType.DEPOSIT, "9999"));
    }

    @Test
    void customerCategoryWinsAndTheFraudDefaultIsNotStored() {
        Transaction draft = new Transaction(1L, 2L, null, 10.0, TransactionType.WITHDRAWAL, "atm");
        TransactionClassifier.apply(draft, "5411", "DINING", "  Corner Store ");
        assertEquals(TransactionCategory.DINING, draft.getCategory());
        assertEquals(Transaction.CategorySource.CUSTOMER, draft.getCategorySource());
        assertEquals("5411", draft.getMerchantCategoryCode());
        assertEquals("Corner Store", draft.getCounterpartyName());

        Transaction deposit = new Transaction(1L, null, 2L, 10.0, TransactionType.DEPOSIT, "pay");
        TransactionClassifier.apply(deposit, null, null, "  ");
        assertEquals(TransactionCategory.INCOME, deposit.getCategory());
        assertEquals(Transaction.CategorySource.SYSTEM, deposit.getCategorySource());
        assertNull(deposit.getMerchantCategoryCode());
        assertNull(deposit.getCounterpartyName());
    }

    @Test
    void invalidMerchantCodeCategoryAndCounterpartyAreRejected() {
        Transaction draft = new Transaction(1L, 2L, null, 10.0, TransactionType.WITHDRAWAL, "x");
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> TransactionClassifier.apply(draft, "601", null, null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> TransactionClassifier.apply(draft, null, "GROCERY", null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> TransactionClassifier.apply(draft, null, null, "!!!")).getStatusCode().value());
    }
}
