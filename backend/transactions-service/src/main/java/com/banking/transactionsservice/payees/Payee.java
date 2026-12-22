package com.banking.transactionsservice.payees;

import com.banking.transactionsservice.entity.Transaction.PaymentRail;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.UUID;

/** Someone a customer pays. Which fields are set depends on {@link #getRail()}; {@link PayeeRules} decides. */
@Entity
@Table(name = "payees", schema = "transactions_service",
        uniqueConstraints = @UniqueConstraint(name = "uq_payee_destination", columnNames = {"user_id", "rail", "destination"}))
public class Payee {
    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private long userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "rail", nullable = false, length = 16)
    private PaymentRail rail;

    @Column(name = "name", nullable = false, length = 80)
    private String name;

    /** Canonical text of where the money goes, the same text the transaction keeps. */
    @Column(name = "destination", nullable = false, length = 280)
    private String destination;

    @Column(name = "bsb", length = 6)
    private String bsb;

    @Column(name = "account_number", length = 9)
    private String accountNumber;

    @Column(name = "pay_id", length = 254)
    private String payId;

    @Column(name = "biller_code", length = 10)
    private String billerCode;

    @Column(name = "crn", length = 20)
    private String crn;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected Payee() {}

    private Payee(long userId, PaymentRail rail, String name, String destination, Instant createdAt) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.rail = rail;
        this.name = name;
        this.destination = destination;
        this.createdAt = createdAt;
    }

    static Payee account(long userId, String name, String bsb, String accountNumber, Instant now) {
        var payee = new Payee(userId, PaymentRail.ACCOUNT, name, bsb.substring(0, 3) + "-" + bsb.substring(3) + " " + accountNumber, now);
        payee.bsb = bsb;
        payee.accountNumber = accountNumber;
        return payee;
    }

    static Payee payId(long userId, String name, String payId, Instant now) {
        var payee = new Payee(userId, PaymentRail.PAYID, name, payId, now);
        payee.payId = payId;
        return payee;
    }

    static Payee bpay(long userId, String billerName, String billerCode, String crn, Instant now) {
        var payee = new Payee(userId, PaymentRail.BPAY, billerName, "Biller " + billerCode + " Ref " + crn, now);
        payee.billerCode = billerCode;
        payee.crn = crn;
        return payee;
    }

    public UUID getId() { return id; }
    public long getUserId() { return userId; }
    public PaymentRail getRail() { return rail; }
    public String getName() { return name; }
    public String getDestination() { return destination; }
    public String getBsb() { return bsb; }
    public String getAccountNumber() { return accountNumber; }
    public String getPayId() { return payId; }
    public String getBillerCode() { return billerCode; }
    public String getCrn() { return crn; }
    public Instant getCreatedAt() { return createdAt; }
}
