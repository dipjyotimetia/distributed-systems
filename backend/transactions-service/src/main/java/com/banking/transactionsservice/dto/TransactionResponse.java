package com.banking.transactionsservice.dto;

import com.banking.transactionsservice.entity.Transaction;

import java.time.LocalDateTime;

public class TransactionResponse {
    
    private Long id;
    private Long userId;
    private Long fromAccountId;
    private Long toAccountId;
    private Double amount;
    /** ISO 4217 currency of amount. Null when the row was stored before the currency was recorded. */
    private String currency;
    private Transaction.TransactionType type;
    private String description;
    private Transaction.TransactionStatus status;
    private LocalDateTime createdAt;
    private LocalDateTime processedAt;
    // Cross-currency transfers only: amount is the debit leg in fxSourceCurrency.
    private String fxQuoteId;
    private String fxRate;
    private String fxSourceCurrency;
    private String fxTargetCurrency;
    private String fxConvertedAmount;
    private Transaction.TransactionCategory category;
    private String merchantCategoryCode;
    private String counterpartyName;
    private Transaction.CategorySource categorySource;
    private Transaction.PaymentRail paymentRail;
    private String payeeDestination;
    
    public TransactionResponse() {}
    
    public TransactionResponse(Long id, Long userId, Long fromAccountId, Long toAccountId, Double amount,
                              Transaction.TransactionType type, String description, 
                              Transaction.TransactionStatus status, LocalDateTime createdAt, 
                              LocalDateTime processedAt) {
        this.id = id;
        this.userId = userId;
        this.fromAccountId = fromAccountId;
        this.toAccountId = toAccountId;
        this.amount = amount;
        this.type = type;
        this.description = description;
        this.status = status;
        this.createdAt = createdAt;
        this.processedAt = processedAt;
    }
    
    public Transaction.PaymentRail getPaymentRail() {
        return paymentRail;
    }

    public void setPaymentRail(Transaction.PaymentRail paymentRail) {
        this.paymentRail = paymentRail;
    }

    public String getPayeeDestination() {
        return payeeDestination;
    }

    public void setPayeeDestination(String payeeDestination) {
        this.payeeDestination = payeeDestination;
    }

    public Long getId() {
        return id;
    }
    
    public void setId(Long id) {
        this.id = id;
    }
    
    public Long getFromAccountId() {
        return fromAccountId;
    }
    
    public void setFromAccountId(Long fromAccountId) {
        this.fromAccountId = fromAccountId;
    }
    
    public Long getToAccountId() {
        return toAccountId;
    }
    
    public void setToAccountId(Long toAccountId) {
        this.toAccountId = toAccountId;
    }
    
    public Double getAmount() {
        return amount;
    }
    
    public void setAmount(Double amount) {
        this.amount = amount;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }
    
    public Transaction.TransactionType getType() {
        return type;
    }
    
    public void setType(Transaction.TransactionType type) {
        this.type = type;
    }
    
    public String getDescription() {
        return description;
    }
    
    public void setDescription(String description) {
        this.description = description;
    }
    
    public Transaction.TransactionStatus getStatus() {
        return status;
    }
    
    public void setStatus(Transaction.TransactionStatus status) {
        this.status = status;
    }
    
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
    
    public LocalDateTime getProcessedAt() {
        return processedAt;
    }
    
    public void setProcessedAt(LocalDateTime processedAt) {
        this.processedAt = processedAt;
    }
    
    public String getFxQuoteId() {
        return fxQuoteId;
    }

    public String getFxRate() {
        return fxRate;
    }

    public String getFxSourceCurrency() {
        return fxSourceCurrency;
    }

    public String getFxTargetCurrency() {
        return fxTargetCurrency;
    }

    public String getFxConvertedAmount() {
        return fxConvertedAmount;
    }

    /** Both legs of a cross-currency transfer: the debit is {@code amount}, the credit the converted amount. */
    public TransactionResponse withFx(String quoteId, String rate, String sourceCurrency, String targetCurrency,
                                      String convertedAmount) {
        this.fxQuoteId = quoteId;
        this.fxRate = rate;
        this.fxSourceCurrency = sourceCurrency;
        this.fxTargetCurrency = targetCurrency;
        this.fxConvertedAmount = convertedAmount;
        return this;
    }

    public Long getUserId() {
        return userId;
    }
    
    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Transaction.TransactionCategory getCategory() {
        return category;
    }

    public void setCategory(Transaction.TransactionCategory category) {
        this.category = category;
    }

    public String getMerchantCategoryCode() {
        return merchantCategoryCode;
    }

    public void setMerchantCategoryCode(String merchantCategoryCode) {
        this.merchantCategoryCode = merchantCategoryCode;
    }

    public String getCounterpartyName() {
        return counterpartyName;
    }

    public void setCounterpartyName(String counterpartyName) {
        this.counterpartyName = counterpartyName;
    }

    public Transaction.CategorySource getCategorySource() {
        return categorySource;
    }

    public void setCategorySource(Transaction.CategorySource categorySource) {
        this.categorySource = categorySource;
    }
}