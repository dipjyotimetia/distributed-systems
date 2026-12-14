package com.banking.accountsservice.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.DecimalMin;
import java.math.BigDecimal;

public class AccountCreateRequest {
    
    @NotBlank(message = "Account type is required")
    @Pattern(regexp = "^(CHECKING|SAVINGS|CREDIT|INVESTMENT)$", message = "Account type must be CHECKING, SAVINGS, CREDIT, or INVESTMENT")
    private String accountType;
    
    @DecimalMin(value = "0.0", message = "Initial balance cannot be negative")
    private BigDecimal initialBalance = BigDecimal.ZERO;
    
    @Pattern(regexp = "^[A-Z]{3}$", message = "Currency must be a three-letter uppercase code")
    private String currency;

    @Size(max = 40, message = "Nickname must be at most 40 characters")
    @Pattern(regexp = "^[\\p{L}\\p{N}][\\p{L}\\p{N} .'\\-]{0,39}$", message = "Invalid account nickname")
    private String nickname;

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getNickname() {
        return nickname;
    }

    /**
     * Trimmed before the constraints above run, so a create request accepts the same labels as
     * {@code PATCH /api/v1/accounts/{id}/nickname}, which trims before it validates.
     */
    public void setNickname(String nickname) {
        this.nickname = nickname == null ? null : nickname.trim();
    }

    public AccountCreateRequest() {}
    
    public AccountCreateRequest(String accountType) {
        this.accountType = accountType;
    }
    
    public AccountCreateRequest(String accountType, BigDecimal initialBalance) {
        this.accountType = accountType;
        this.initialBalance = initialBalance;
    }
    
    public String getAccountType() {
        return accountType;
    }
    
    public void setAccountType(String accountType) {
        this.accountType = accountType;
    }
    
    public BigDecimal getInitialBalance() {
        return initialBalance;
    }
    
    public void setInitialBalance(BigDecimal initialBalance) {
        this.initialBalance = initialBalance;
    }
}