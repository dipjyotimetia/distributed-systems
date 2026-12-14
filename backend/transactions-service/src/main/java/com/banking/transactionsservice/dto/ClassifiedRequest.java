package com.banking.transactionsservice.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Optional classification carried on a payment request. Null fields are left for the server to assign.
 * An empty string is rejected.
 */
public class ClassifiedRequest {

    @Pattern(regexp = "^[0-9]{4}$", message = "merchantCategoryCode must be four digits")
    private String merchantCategoryCode;

    @Pattern(
            regexp = "^(INCOME|TRANSFER|CASH|GROCERIES|DINING|TRANSPORT|TRAVEL|UTILITIES|SHOPPING|HEALTH|ENTERTAINMENT|EDUCATION|INSURANCE|FEES|OTHER)$",
            message = "Invalid transaction category")
    private String category;

    @Size(max = 80, message = "Counterparty name must be at most 80 characters")
    @Pattern(regexp = "^[\\p{L}\\p{N}][\\p{L}\\p{N} &.,'/\\-]{0,79}$", message = "Invalid counterparty name")
    private String counterpartyName;

    public String getMerchantCategoryCode() {
        return merchantCategoryCode;
    }

    public void setMerchantCategoryCode(String merchantCategoryCode) {
        this.merchantCategoryCode = merchantCategoryCode;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getCounterpartyName() {
        return counterpartyName;
    }

    public void setCounterpartyName(String counterpartyName) {
        this.counterpartyName = counterpartyName;
    }

    public void copyClassificationTo(ClassifiedRequest target) {
        target.setMerchantCategoryCode(merchantCategoryCode);
        target.setCategory(category);
        target.setCounterpartyName(counterpartyName);
    }
}
