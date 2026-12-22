package com.banking.transactionsservice.entity;

import jakarta.persistence.*;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "transactions", schema = "transactions_service")
public class Transaction {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    
    @NotNull
    @Column(name = "user_id", nullable = false)
    private Long userId;
    
    @Column(name = "from_account_id")
    private Long fromAccountId;
    
    @Column(name = "to_account_id")
    private Long toAccountId;
    
    @NotNull
    @Positive
    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;
    
    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, length = 20)
    private TransactionType type;
    
    @Column(name = "description", length = 500)
    private String description;
    
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private TransactionStatus status = TransactionStatus.PENDING;
    
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
    
    @Column(name = "processed_at")
    private LocalDateTime processedAt;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "idempotency_hash", length = 64)
    private String idempotencyHash;
    
    @Column(name = "movement_posting", nullable = false)
    private boolean movementPosting;

    @Column(name = "movement_id", unique = true)
    private UUID movementId;

    /** Currency of the source account; null means the limit currency. */
    @Column(name = "source_currency", length = 3)
    private String sourceCurrency;

    @Column(name = "resolved_by")
    private Long resolvedBy;

    @Column(name = "fx_quote_id")
    private UUID fxQuoteId;

    @Column(name = "fx_rate", precision = 19, scale = 8)
    private BigDecimal fxRate;

    @Column(name = "fx_source_currency", length = 3)
    private String fxSourceCurrency;

    @Column(name = "fx_target_currency", length = 3)
    private String fxTargetCurrency;

    /** Target leg of an FX transfer in the target currency's minor unit; {@link #amount} is the source leg. */
    @Column(name = "fx_converted_amount", precision = 19, scale = 4)
    private BigDecimal fxConvertedAmount;

    /** Spending category. Existing constructors leave {@link TransactionCategory#OTHER} until classification runs. */
    @Enumerated(EnumType.STRING)
    @Column(name = "category", nullable = false, length = 32)
    private TransactionCategory category = TransactionCategory.OTHER;

    /** ISO 18245 code the caller sent. The fraud default is not stored here. */
    @Column(name = "merchant_category_code", length = 4)
    private String merchantCategoryCode;

    @Column(name = "counterparty_name", length = 80)
    private String counterpartyName;

    @Enumerated(EnumType.STRING)
    @Column(name = "category_source", nullable = false, length = 16)
    private CategorySource categorySource = CategorySource.SYSTEM;

    public void setMovementPosting(boolean movementPosting) {
        this.movementPosting = movementPosting;
    }

    /** Outgoing payments to a saved payee only. The row keeps its own copy, so deleting the payee changes nothing. */
    @Enumerated(EnumType.STRING)
    @Column(name = "payment_rail", length = 16)
    private PaymentRail paymentRail;

    @Column(name = "payee_destination", length = 280)
    private String payeeDestination;

    /** Set when the payee's account is held here, so the ledger credits it. Internal: never sent to the payer. */
    @Column(name = "payee_account_id")
    private Long payeeAccountId;

    @Column(name = "payee_user_id")
    private Long payeeUserId;

    /** The payer as the receiving customer sees them. */
    @Column(name = "payer_name", length = 80)
    private String payerName;

    /** On the receiving customer's row, the payer's transaction it came from. */
    @Column(name = "received_from_id", unique = true)
    private Long receivedFromId;

    public Transaction() {}
    
    public Transaction(Long userId, Long fromAccountId, Long toAccountId, Double amount,
                      TransactionType type, String description) {
        this(userId, fromAccountId, toAccountId, amount == null ? null
                : BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP), type, description);
    }

    public Transaction(Long userId, Long fromAccountId, Long toAccountId, BigDecimal amount,
                      TransactionType type, String description) {
        this.userId = userId;
        this.fromAccountId = fromAccountId;
        this.toAccountId = toAccountId;
        this.amount = amount;
        this.type = type;
        this.description = description;
        this.status = TransactionStatus.PENDING;
    }
    
    /** The receiving customer's side of a completed payment to this bank's own account. */
    public static Transaction receivedFrom(Transaction payment, LocalDateTime processedAt) {
        var received = new Transaction(payment.payeeUserId, null, payment.payeeAccountId, payment.amount,
                TransactionType.DEPOSIT, payment.description);
        received.receivedFromId = payment.id;
        received.counterpartyName = payment.payerName;
        received.sourceCurrency = payment.sourceCurrency;
        received.category = TransactionCategory.TRANSFER;
        received.status = TransactionStatus.COMPLETED;
        received.processedAt = processedAt;
        return received;
    }

    public void setPayeeAccount(long accountId, long userId, String payerName) {
        this.payeeAccountId = accountId;
        this.payeeUserId = userId;
        this.payerName = payerName;
    }

    public Long getPayeeAccountId() { return payeeAccountId; }
    public Long getPayeeUserId() { return payeeUserId; }
    public String getPayerName() { return payerName; }
    public Long getReceivedFromId() { return receivedFromId; }

    // Getters and Setters
    public Long getId() {
        return id;
    }
    
    public void setId(Long id) {
        this.id = id;
    }
    
    public Long getUserId() {
        return userId;
    }
    
    public void setUserId(Long userId) {
        this.userId = userId;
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
    
    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(Double amount) {
        this.amount = amount == null ? null : BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP);
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public UUID getMovementId() {
        return movementId;
    }

    public void setMovementId(UUID movementId) {
        this.movementId = movementId;
    }
    
    public TransactionType getType() {
        return type;
    }
    
    public void setType(TransactionType type) {
        this.type = type;
    }
    
    public String getDescription() {
        return description;
    }
    
    public void setDescription(String description) {
        this.description = description;
    }
    
    public TransactionStatus getStatus() {
        return status;
    }
    
    public void setStatus(TransactionStatus status) {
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

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getIdempotencyHash() {
        return idempotencyHash;
    }

    public void setIdempotencyHash(String idempotencyHash) {
        this.idempotencyHash = idempotencyHash;
    }
    
    public String getSourceCurrency() {
        return sourceCurrency;
    }

    public void setSourceCurrency(String sourceCurrency) {
        this.sourceCurrency = sourceCurrency;
    }

    public Long getResolvedBy() {
        return resolvedBy;
    }

    /** Currency in which this movement is charged against limits, or null for the limit currency. */
    public String limitCurrency() {
        return fxSourceCurrency != null ? fxSourceCurrency : sourceCurrency;
    }

    public UUID getFxQuoteId() {
        return fxQuoteId;
    }

    public BigDecimal getFxRate() {
        return fxRate;
    }

    public String getFxSourceCurrency() {
        return fxSourceCurrency;
    }

    public String getFxTargetCurrency() {
        return fxTargetCurrency;
    }

    public BigDecimal getFxConvertedAmount() {
        return fxConvertedAmount;
    }

    public void setFx(UUID quoteId, BigDecimal rate, String sourceCurrency, String targetCurrency,
                      BigDecimal convertedAmount) {
        this.fxQuoteId = quoteId;
        this.fxRate = rate;
        this.fxSourceCurrency = sourceCurrency;
        this.fxTargetCurrency = targetCurrency;
        this.fxConvertedAmount = convertedAmount;
    }

    public TransactionCategory getCategory() {
        return category;
    }

    public void setCategory(TransactionCategory category) {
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

    public CategorySource getCategorySource() {
        return categorySource;
    }

    public void setCategorySource(CategorySource categorySource) {
        this.categorySource = categorySource;
    }

    public enum TransactionCategory {
        INCOME,
        TRANSFER,
        CASH,
        GROCERIES,
        DINING,
        TRANSPORT,
        TRAVEL,
        UTILITIES,
        SHOPPING,
        HEALTH,
        ENTERTAINMENT,
        EDUCATION,
        INSURANCE,
        FEES,
        OTHER
    }

    /** How an outgoing payment is addressed: BSB and account number, PayID, or BPAY biller code. */
    public enum PaymentRail {
        ACCOUNT,
        PAYID,
        BPAY
    }

    public PaymentRail getPaymentRail() {
        return paymentRail;
    }

    public String getPayeeDestination() {
        return payeeDestination;
    }

    /** Set before the idempotency lookup, because the fingerprint covers where the money goes. */
    public void setPayee(PaymentRail rail, String destination) {
        this.paymentRail = rail;
        this.payeeDestination = destination;
    }

    public enum CategorySource {
        SYSTEM,
        CUSTOMER
    }

    public enum TransactionType {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER
    }
    
    public enum TransactionStatus {
        PENDING,
        COMPLETED,
        FAILED,
        CANCELLED,
        /** Large transfer awaiting operator release; no money has moved and no ledger hold exists. */
        HELD
    }
}