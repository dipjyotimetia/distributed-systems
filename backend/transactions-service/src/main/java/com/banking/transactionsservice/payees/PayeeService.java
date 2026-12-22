package com.banking.transactionsservice.payees;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.AccountsServiceClient.Destination;
import com.banking.transactionsservice.client.CustomerDirectory;
import com.banking.transactionsservice.contract.model.PayeeCreateRequest;
import com.banking.transactionsservice.contract.model.PayeeNameCheckRequest;
import com.banking.transactionsservice.contract.model.PayeePaymentRequest;
import com.banking.transactionsservice.dto.PayeePayment;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction.PaymentRail;
import com.banking.transactionsservice.payees.PayeeProperties.Biller;
import com.banking.transactionsservice.scheduled.ScheduledPaymentStore;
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
    private final AccountsServiceClient accounts;
    private final CustomerDirectory customers;
    private final ScheduledPaymentStore schedules;
    private final Clock clock;

    public PayeeService(PayeeRepository payees, PayeeProperties properties, TransactionService transactions,
                        AccountsServiceClient accounts, CustomerDirectory customers, ScheduledPaymentStore schedules,
                        Clock clock) {
        this.accounts = accounts;
        this.customers = customers;
        this.schedules = schedules;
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
                String number = PayeeRules.accountNumber(request.getAccountNumber());
                String name = PayeeRules.name(request.getName());
                if (heldHere(bsb)) {
                    customerAccount(userId, bsb, number);
                }
                yield Payee.account(userId, name, bsb, number, clock.instant());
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
        Payee payee = require(userId, id);
        if (schedules.hasActive(userId, id)) {
            throw new CodedProblemException(HttpStatus.CONFLICT, "PAYEE_HAS_SCHEDULED_PAYMENTS",
                    "Cancel your scheduled payments to " + payee.getName() + " first");
        }
        payees.delete(payee);
    }

    /**
     * Compares the name a customer typed with the name on the account, before they save or pay it. Only accounts at
     * this bank can be checked: there is no connection to the industry Confirmation of Payee service.
     */
    public NameMatch checkName(long userId, PayeeNameCheckRequest request) {
        String name = PayeeRules.name(request.getName());
        String bsb = PayeeRules.bsb(request.getBsb());
        String number = PayeeRules.accountNumber(request.getAccountNumber());
        if (!heldHere(bsb)) {
            return NameMatch.UNAVAILABLE;
        }
        return customers.nameOf(customerAccount(userId, bsb, number).userId())
                .map(actual -> NameMatch.compare(name, actual)).orElse(NameMatch.UNAVAILABLE);
    }

    private boolean heldHere(String bsb) {
        return bsb.equals(properties.bankBsb());
    }

    /** Another customer's account at this bank that can receive a payment. */
    private Destination customerAccount(long userId, String bsb, String number) {
        Destination found = accounts.resolve(bsb, number).orElseThrow(() -> PayeeRules.invalid("accountNumber",
                "We can't find that account. Check the number with the person you're paying"));
        if (found.userId() == userId) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYEE_OWN_ACCOUNT",
                    "That's one of your own accounts. Use Transfer to move money between them");
        }
        if (!found.active() || !"AUD".equals(found.currency())) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYEE_ACCOUNT_UNAVAILABLE",
                    "That account can't receive payments right now");
        }
        return found;
    }

    private PayeePayment.Receiver receiver(long userId, Payee payee) {
        if (payee.getRail() != PaymentRail.ACCOUNT || !heldHere(payee.getBsb())) {
            return null;
        }
        Destination account = customerAccount(userId, payee.getBsb(), payee.getAccountNumber());
        return new PayeePayment.Receiver(account.accountId(), account.userId(),
                customers.nameOf(userId).orElse("Apex Bank customer"));
    }

    public Biller biller(String code) {
        String normal = PayeeRules.billerCode(code);
        return properties.biller(normal).orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND,
                "BILLER_NOT_FOUND", "We can't find that biller code. Check the number on your bill"));
    }

    public TransactionResponse pay(long userId, PayeePaymentRequest request, HttpServletRequest httpRequest) {
        return transactions.payPayee(prepare(userId, request.getPayeeId(), request.getFromAccountId(),
                amount(request.getAmount()), request.getReference()), userId, httpRequest);
    }

    /** Checks a payment and resolves its payee. Nothing is sent. */
    public PayeePayment prepare(long userId, UUID payeeId, long fromAccountId, BigDecimal amount, String reference) {
        Payee payee = require(userId, payeeId);
        String mcc = payee.getRail() == PaymentRail.BPAY
                ? biller(payee.getBillerCode()).merchantCategory() : MONEY_TRANSFER;
        return new PayeePayment(fromAccountId, amount, payee.getRail(), payee.getName(), payee.getDestination(), mcc,
                reference(payee.getRail(), reference), () -> receiver(userId, payee));
    }

    private Payee require(long userId, UUID id) {
        return payees.findByIdAndUserId(id, userId).orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND,
                "PAYEE_NOT_FOUND", "Payee not found"));
    }

    public static BigDecimal amount(String value) {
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
