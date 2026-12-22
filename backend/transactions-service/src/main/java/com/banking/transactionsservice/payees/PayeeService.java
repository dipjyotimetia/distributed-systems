package com.banking.transactionsservice.payees;

import com.banking.transactionsservice.contract.model.PayeeCreateRequest;
import com.banking.transactionsservice.contract.model.PayeePaymentRequest;
import com.banking.transactionsservice.dto.PayeePayment;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction.PaymentRail;
import com.banking.transactionsservice.payees.PayeeProperties.Biller;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.TransactionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

/** The customer's address book and the payments made to it. */
@Service
public class PayeeService {
    /** Direct entry carries 18 characters of lodgement reference; a PayID payment carries up to 280. */
    private static final int ACCOUNT_REFERENCE = 18;
    private static final int PAYID_REFERENCE = 280;
    /** ISO 18245 money transfer, the category of a payment to a person or business account. */
    private static final String MONEY_TRANSFER = "4829";

    private final PayeeRepository payees;
    private final PayeeProperties properties;
    private final TransactionService transactions;
    private final Clock clock;

    public PayeeService(PayeeRepository payees, PayeeProperties properties, TransactionService transactions, Clock clock) {
        this.payees = payees;
        this.properties = properties;
        this.transactions = transactions;
        this.clock = clock;
    }

    public List<Payee> list(long userId) {
        return payees.findByUserIdOrderByNameAscCreatedAtAsc(userId);
    }

    public Payee create(long userId, PayeeCreateRequest request) {
        if (request.getRail() == null) {
            throw PayeeRules.invalid("rail", "Choose how you want to pay");
        }
        Payee payee = switch (request.getRail()) {
            case ACCOUNT -> {
                String bsb = PayeeRules.bsb(request.getBsb());
                if (bsb.equals(properties.bankBsb())) {
                    // The ledger moves money between accounts of one owner only (docs/general-ledger.md). Sent
                    // through clearing, the money would leave the payer and never reach the other customer.
                    throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYEE_SAME_BANK_UNSUPPORTED",
                            "Payments to accounts at this bank aren't available yet. "
                                    + "Use Transfer to move money between your own accounts");
                }
                yield Payee.account(userId, PayeeRules.name(request.getName()), bsb,
                        PayeeRules.accountNumber(request.getAccountNumber()), clock.instant());
            }
            case PAYID -> Payee.payId(userId, PayeeRules.name(request.getName()),
                    PayeeRules.payId(request.getPayId()), clock.instant());
            case BPAY -> {
                Biller biller = biller(request.getBillerCode());
                yield Payee.bpay(userId, biller.name(), biller.code(), PayeeRules.crn(request.getCrn()), clock.instant());
            }
        };
        try {
            return payees.saveAndFlush(payee);
        } catch (DataIntegrityViolationException duplicate) {
            throw new CodedProblemException(HttpStatus.CONFLICT, "PAYEE_EXISTS", "You have already saved this payee", duplicate);
        }
    }

    public void delete(long userId, UUID id) {
        payees.delete(require(userId, id));
    }

    public Biller biller(String code) {
        String normal = PayeeRules.billerCode(code);
        return properties.biller(normal).orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND,
                "BILLER_NOT_FOUND", "We can't find that biller code. Check the number on your bill"));
    }

    public TransactionResponse pay(long userId, PayeePaymentRequest request, HttpServletRequest httpRequest) {
        Payee payee = require(userId, request.getPayeeId());
        String mcc = payee.getRail() == PaymentRail.BPAY
                ? biller(payee.getBillerCode()).merchantCategory() : MONEY_TRANSFER;
        return transactions.payPayee(new PayeePayment(request.getFromAccountId(), amount(request.getAmount()),
                payee.getRail(), payee.getName(), payee.getDestination(), mcc,
                reference(payee.getRail(), request.getReference())), userId, httpRequest);
    }

    private Payee require(long userId, UUID id) {
        return payees.findByIdAndUserId(id, userId).orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND,
                "PAYEE_NOT_FOUND", "Payee not found"));
    }

    private static BigDecimal amount(String value) {
        if (value == null || !value.matches("[0-9]{1,12}(\\.[0-9]{1,2})?")) {
            throw invalidPayment("Enter an amount in dollars and cents");
        }
        BigDecimal amount = new BigDecimal(value).setScale(2);
        if (amount.signum() <= 0) {
            throw invalidPayment("Enter an amount greater than zero");
        }
        return amount;
    }

    private static String reference(PaymentRail rail, String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) return null;
        if (rail == PaymentRail.BPAY) {
            throw invalidPayment("A BPAY payment is identified by its customer reference number, not a message");
        }
        int longest = rail == PaymentRail.ACCOUNT ? ACCOUNT_REFERENCE : PAYID_REFERENCE;
        if (text.length() > longest || text.chars().anyMatch(Character::isISOControl)) {
            throw invalidPayment("The reference can have at most " + longest + " characters");
        }
        return text;
    }

    private static CodedProblemException invalidPayment(String detail) {
        return new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYMENT_INVALID", detail);
    }
}
