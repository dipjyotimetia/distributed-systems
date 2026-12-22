package com.banking.transactionsservice.service;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.fx.CurrencyMath;
import com.banking.transactionsservice.fx.FxQuoteService;
import com.banking.transactionsservice.fx.RateLock;
import com.banking.transactionsservice.limits.LimitService;
import com.banking.transactionsservice.dto.*;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.entity.Transaction.TransactionType;
import com.banking.transactionsservice.repository.TransactionRepository;
import io.opentelemetry.api.metrics.DoubleHistogram;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Set;
import java.util.List;
import java.util.stream.Collectors;

@Service
@Transactional
public class TransactionService {
    
    private static final Logger logger = LoggerFactory.getLogger(TransactionService.class);

    /** ISO 18245 merchant category sent to fraud for deposits and withdrawals: financial institutions. */
    static final String BRANCH_MERCHANT_CATEGORY = "6011";
    /** Default for transfers when the request does not carry a merchant category: 4829, money transfer. */
    static final String DEFAULT_TRANSFER_MERCHANT_CATEGORY = "4829";

    @Value("${fraud.transfer-merchant-category:" + DEFAULT_TRANSFER_MERCHANT_CATEGORY + "}")
    private String transferMerchantCategory = DEFAULT_TRANSFER_MERCHANT_CATEGORY;

    @Value("${transactions.legacy.require-idempotency-key:false}")
    private boolean requireIdempotencyKey;

    /** Caller-supplied ISO 18245 code when present; otherwise the fixed fraud default for the type. */
    private String screeningCategory(Transaction draft) {
        return draft.getMerchantCategoryCode() != null
                ? draft.getMerchantCategoryCode() : merchantCategory(draft.getType().name());
    }

    /** Deterministic for a given type. Used only when the request did not carry a merchant category. */
    String merchantCategory(String transactionType) {
        return merchantCategory(transactionType, transferMerchantCategory);
    }

    /**
     * The ISO 18245 merchant category fraud screens a movement under, by type. Shared with
     * {@link CustomerMovements} so both money-movement paths send fraud the same four-digit code.
     */
    static String merchantCategory(String transactionType, String transferMerchantCategory) {
        if ("DEPOSIT".equals(transactionType) || "WITHDRAWAL".equals(transactionType)) {
            return BRANCH_MERCHANT_CATEGORY;
        }
        return transferMerchantCategory == null || transferMerchantCategory.isBlank()
                ? DEFAULT_TRANSFER_MERCHANT_CATEGORY : transferMerchantCategory;
    }

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private MovementCoordinator movementCoordinator;
    
    @Autowired
    private AccountsServiceClient accountsServiceClient;

    @Autowired
    private FraudServiceClient fraudServiceClient;

    @Autowired
    private PaymentComplianceService paymentComplianceService;

    @Autowired
    private com.banking.transactionsservice.client.AccountCurrencyClient accountCurrencyClient;

    @Autowired
    private LimitService limitService;

    @Autowired
    private FxQuoteService fxQuoteService;

    @Autowired
    private TransferHoldService transferHoldService;

    @Autowired
    private DoubleHistogram depositAmountHistogram;

    @Autowired
    private DoubleHistogram withdrawAmountHistogram;

    @Autowired
    private DoubleHistogram transferAmountHistogram;

    
    private static final Set<String> SORTABLE_FIELDS = Set.of(
            "id", "createdAt", "processedAt", "amount", "type", "status", "category");
    private static final Sort NEWEST_FIRST = Sort.by(Sort.Direction.DESC, "createdAt", "id");

    @Transactional(readOnly = true)
    public Object queryTransactions(Long userId, TransactionQuery query, boolean search, HttpServletRequest request) {
        requireAccountOwnership(query.accountId(), request);
        if (!search && query.isUnfiltered()) {
            return getUserTransactions(userId);
        }
        LocalDateTime start = parseDate(query.startDate(), false);
        LocalDateTime end = parseDate(query.endDate(), true);
        Specification<Transaction> filters = (root, criteria, builder) -> {
            var predicates = new ArrayList<Predicate>();
            predicates.add(builder.equal(root.get("userId"), userId));
            if (query.accountId() != null) {
                predicates.add(builder.or(builder.equal(root.get("fromAccountId"), query.accountId()),
                        builder.equal(root.get("toAccountId"), query.accountId())));
            }
            if (query.type() != null) predicates.add(builder.equal(root.get("type"), query.type()));
            if (query.status() != null) predicates.add(builder.equal(root.get("status"), query.status()));
            if (start != null) predicates.add(builder.greaterThanOrEqualTo(root.get("createdAt"), start));
            if (end != null) predicates.add(builder.lessThanOrEqualTo(root.get("createdAt"), end));
            if (query.minAmount() != null) predicates.add(builder.ge(root.get("amount"), query.minAmount()));
            if (query.maxAmount() != null) predicates.add(builder.le(root.get("amount"), query.maxAmount()));
            if (query.category() != null) predicates.add(builder.equal(root.get("category"), query.category()));
            if (query.description() != null && !query.description().isBlank()) {
                predicates.add(like(builder, root.get("description"), query.description()));
            }
            if (query.q() != null && !query.q().isBlank()) {
                predicates.add(builder.or(
                        like(builder, root.get("description"), query.q()),
                        like(builder, root.get("counterpartyName"), query.q())));
            }
            return builder.and(predicates.toArray(Predicate[]::new));
        };
        Sort sort = transactionSort(query.sort());
        if (!search && query.page() == null && query.size() == null) {
            return transactionRepository.findAll(filters, sort).stream().map(this::convertToResponse).toList();
        }
        int page = query.page() == null ? 0 : query.page();
        int size = query.size() == null ? 10 : query.size();
        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid page or size");
        }
        return transactionRepository.findAll(filters, PageRequest.of(page, size, sort)).map(this::convertToResponse);
    }

    @Transactional(readOnly = true)
    public List<TransactionResponse> recentTransactions(Long userId, int limit) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid limit");
        }
        Specification<Transaction> owned = (root, criteria, builder) -> builder.equal(root.get("userId"), userId);
        return transactionRepository.findAll(owned, PageRequest.of(0, limit, NEWEST_FIRST))
                .map(this::convertToResponse).getContent();
    }

    @Transactional(readOnly = true)
    public TransactionSummary summarize(Long userId, Long accountId, HttpServletRequest request) {
        requireAccountOwnership(accountId, request);
        var byType = new EnumMap<TransactionType, Long>(TransactionType.class);
        var byStatus = new EnumMap<TransactionStatus, Long>(TransactionStatus.class);
        for (var type : TransactionType.values()) byType.put(type, 0L);
        for (var status : TransactionStatus.values()) byStatus.put(status, 0L);
        long total = 0;
        for (var group : transactionRepository.summarize(userId, accountId)) {
            byType.merge(group.getType(), group.getTotal(), Long::sum);
            byStatus.merge(group.getStatus(), group.getTotal(), Long::sum);
            total += group.getTotal();
        }
        return new TransactionSummary(total, byType.get(TransactionType.DEPOSIT),
                byType.get(TransactionType.WITHDRAWAL), byType.get(TransactionType.TRANSFER),
                byStatus.get(TransactionStatus.PENDING), byStatus.get(TransactionStatus.COMPLETED),
                byStatus.get(TransactionStatus.FAILED), byType, byStatus);
    }

    private void requireAccountOwnership(Long accountId, HttpServletRequest request) {
        if (accountId != null && !accountsServiceClient.validateAccountOwnership(accountId, request)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found");
        }
    }

    private static Sort transactionSort(String value) {
        if (value == null || value.isBlank()) return NEWEST_FIRST;
        String[] parts = value.split(",", -1);
        if (parts.length != 2 || !SORTABLE_FIELDS.contains(parts[0])) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid transaction sort");
        }
        Sort.Direction direction = Sort.Direction.fromOptionalString(parts[1])
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid sort direction"));
        Sort primary = Sort.by(direction, parts[0]);
        return parts[0].equals("id") ? primary : primary.and(Sort.by(direction, "id"));
    }

    private static LocalDateTime parseDate(String value, boolean end) {
        if (value == null) return null;
        try {
            if (value.length() != 10) return LocalDateTime.parse(value);
            LocalDate date = LocalDate.parse(value);
            return end ? date.atTime(java.time.LocalTime.MAX) : date.atStartOfDay();
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid transaction date");
        }
    }

    @Transactional(readOnly = true)
    public TransactionResponse getTransaction(Long id, Long userId) {
        return convertToResponse(requireOwnedTransaction(id, userId));
    }

    /** Customer override. Does not move money and is not part of the idempotency fingerprint. */
    public TransactionResponse recategorize(Long id, Long userId, String category) {
        Transaction transaction = requireOwnedTransaction(id, userId);
        transaction.setCategory(TransactionClassifier.parseCategory(category));
        transaction.setCategorySource(Transaction.CategorySource.CUSTOMER);
        return convertToResponse(transactionRepository.saveAndFlush(transaction));
    }

    /**
     * Completed movements in {@code [start, end)}. Both bounds are required together; omitting both is the
     * last 30 UTC days through tomorrow. Withdrawals are spending, deposits income, transfers internal.
     */
    @Transactional(readOnly = true)
    public SpendingBreakdown spending(Long userId, String startText, String endText, Long accountId,
                                      HttpServletRequest request) {
        requireAccountOwnership(accountId, request);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate start;
        LocalDate end;
        if (startText == null && endText == null) {
            end = today.plusDays(1);
            start = end.minusDays(30);
        } else if (startText == null || endText == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "start and end must be supplied together");
        } else {
            start = parseDay(startText);
            end = parseDay(endText);
        }
        if (!start.isBefore(end) || ChronoUnit.DAYS.between(start, end) > 366) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid spending window");
        }
        var rows = transactionRepository.spending(userId, accountId, start.atStartOfDay(), end.atStartOfDay())
                .stream()
                .map(row -> new SpendingReport.Row(row.getCategory(), statedCurrency(row, request), row.getType(),
                        row.getTotal(), row.getAmount()))
                .toList();
        return SpendingReport.assemble(rows, limitService.limitCurrency(), start, end);
    }

    /**
     * The currency a spending row's amount is in. Rows written before the source currency was stored carry
     * none, so it is the currency of the account the amount left (or, for a deposit, entered).
     * Labelling them with the limit currency would sum different currencies under one label.
     */
    private String statedCurrency(TransactionRepository.CategoryAggregate row, HttpServletRequest request) {
        if (row.getSourceCurrency() != null && !row.getSourceCurrency().isBlank()) {
            return row.getSourceCurrency();
        }
        Long account = row.getFromAccountId() != null ? row.getFromAccountId() : row.getToAccountId();
        return account == null ? null : accountCurrencyClient.currencyOf(account, request);
    }

    private static LocalDate parseDay(String value) {
        try {
            if (value.length() != 10) {
                throw new DateTimeParseException("expected a date", value, 0);
            }
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid spending date");
        }
    }

    public TransactionResponse cancelTransaction(Long id, Long userId) {
        transactionRepository.cancelPending(id, userId, Transaction.TransactionStatus.PENDING,
                Transaction.TransactionStatus.CANCELLED, LocalDateTime.now());
        Transaction transaction = requireOwnedTransaction(id, userId);
        if (transaction.getStatus() != Transaction.TransactionStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only pending transactions can be cancelled");
        }
        return convertToResponse(transaction);
    }

    /** The caller's own transaction entity, for internal read APIs that need the exact stored amount. */
    @Transactional(readOnly = true)
    public Transaction getOwnedTransaction(Long id, Long userId) {
        return requireOwnedTransaction(id, userId);
    }

    /** Currency a transaction without a recorded source currency is stated in. */
    public String defaultCurrency() {
        return limitService.limitCurrency();
    }

    private Transaction requireOwnedTransaction(Long id, Long userId) {
        return transactionRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transaction not found"));
    }

    public List<TransactionResponse> getUserTransactions(Long userId) {
        logger.info("Fetching transactions for user: {}", userId);
        List<Transaction> transactions = transactionRepository.findByUserIdOrderByCreatedAtDesc(userId);
        return transactions.stream()
                .map(this::convertToResponse)
                .collect(Collectors.toList());
    }
    
    public List<TransactionResponse> getUserTransactionsByAccount(Long userId, Long accountId) {
        logger.info("Fetching transactions for user: {} and account: {}", userId, accountId);
        List<Transaction> transactions = transactionRepository.findByUserIdAndAccountIdOrderByCreatedAtDesc(userId, accountId);
        return transactions.stream()
                .map(this::convertToResponse)
                .collect(Collectors.toList());
    }
    
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse deposit(DepositRequest request, Long userId, HttpServletRequest httpRequest) {
        logger.info("Processing deposit for user: {}, account: {}, amount: {}",
                   userId, request.getAccountId(), request.getAmount());

        Transaction draft = new Transaction(userId, null, request.getAccountId(),
                request.getAmount(), Transaction.TransactionType.DEPOSIT, request.getDescription());
        var existing = recoverLegacyIntent(draft, httpRequest);
        if (existing != null) return existing;
        TransactionClassifier.apply(draft, request.getMerchantCategoryCode(), request.getCategory(), request.getCounterpartyName());
        draft.setSourceCurrency(accountCurrencyClient.currencyOf(request.getAccountId(), httpRequest));

        // Fraud check before processing
        var fraudResult = fraudServiceClient.checkTransaction(
                String.valueOf(request.getAccountId()), String.valueOf(userId),
                request.getAmount(), "DEPOSIT", screeningCategory(draft));
        if (!fraudResult.getApproved()) {
            throw new RuntimeException("Transaction rejected by fraud check: " + fraudResult.getReason());
        }

        return complete(draft, httpRequest,
                () -> depositAmountHistogram.record(request.getAmount().doubleValue()),
                saved -> paymentComplianceService.notifyProviders(saved.getId(), "DEPOSIT", request.getAmount()));
    }
    
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse withdraw(WithdrawRequest request, Long userId, HttpServletRequest httpRequest) {
        logger.info("Processing withdrawal for user: {}, account: {}, amount: {}",
                   userId, request.getAccountId(), request.getAmount());

        Transaction draft = new Transaction(userId, request.getAccountId(), null,
                request.getAmount(), Transaction.TransactionType.WITHDRAWAL, request.getDescription());
        var existing = recoverLegacyIntent(draft, httpRequest);
        if (existing != null) return existing;
        TransactionClassifier.apply(draft, request.getMerchantCategoryCode(), request.getCategory(), request.getCounterpartyName());
        accountCurrencyClient.requirePayable(request.getAccountId(), httpRequest);
        draft.setSourceCurrency(accountCurrencyClient.currencyOf(request.getAccountId(), httpRequest));
        limitService.checkPerTransaction(userId, draft.getAmount(), draft.limitCurrency());

        // Fraud check before processing
        var fraudResult = fraudServiceClient.checkTransaction(
                String.valueOf(request.getAccountId()), String.valueOf(userId),
                request.getAmount(), "WITHDRAWAL", screeningCategory(draft));
        if (!fraudResult.getApproved()) {
            throw new RuntimeException("Transaction rejected by fraud check: " + fraudResult.getReason());
        }

        if (limitService.requiresHold(userId, draft.getAmount(), draft.limitCurrency())) {
            return complete(draft, httpRequest, () -> { }, saved -> { }, transferHoldService::hold);
        }
        return complete(draft, httpRequest,
                () -> withdrawAmountHistogram.record(request.getAmount().doubleValue()),
                saved -> paymentComplianceService.notifyProviders(saved.getId(), "WITHDRAWAL", request.getAmount()));
    }
    
    /**
     * Pays a saved payee from one of the caller's accounts, with the limits, hold threshold and fraud screening of a
     * withdrawal. A payee at another bank is a one-sided debit settled against clearing. A payee at this bank is
     * credited in the same ledger movement and gets a DEPOSIT of their own.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse payPayee(PayeePayment payment, Long userId, HttpServletRequest httpRequest) {
        return payPayee(payment, userId, Idempotency.required(httpRequest, requireIdempotencyKey),
                () -> {
                    accountCurrencyClient.requirePayable(payment.fromAccountId(), httpRequest);
                    return accountCurrencyClient.currencyOf(payment.fromAccountId(), httpRequest);
                });
    }

    /**
     * The same payment made for the customer when a schedule falls due. There is no signed-in request then, so the
     * paying account was checked when the schedule was made; the ledger still refuses an account they do not own.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse payScheduled(PayeePayment payment, Long userId, String idempotencyKey) {
        return payPayee(payment, userId, idempotencyKey, () -> "AUD");
    }

    /** What became of the payment made under this key, or empty when none was recorded. */
    @Transactional(readOnly = true)
    public java.util.Optional<TransactionResponse> findByKey(Long userId, String idempotencyKey) {
        return transactionRepository.findByUserIdAndIdempotencyKey(userId, idempotencyKey).map(this::convertToResponse);
    }

    private TransactionResponse payPayee(PayeePayment payment, Long userId, String key,
                                         java.util.function.Supplier<String> currency) {
        Transaction draft = new Transaction(userId, payment.fromAccountId(), null, payment.amount(),
                Transaction.TransactionType.WITHDRAWAL, payment.reference());
        draft.setPayee(payment.rail(), payment.destination());
        var existing = recoverLegacyIntent(draft, key);
        if (existing != null) return existing;
        TransactionClassifier.apply(draft, payment.merchantCategoryCode(), null, payment.payeeName());
        draft.setSourceCurrency(currency.get());
        if (!"AUD".equals(draft.getSourceCurrency())) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYMENT_CURRENCY_UNSUPPORTED",
                    "Payments to BSB, PayID and BPAY payees are made from Australian dollar accounts");
        }
        var receiver = payment.receiver().get();
        if (receiver != null) {
            draft.setPayeeAccount(receiver.accountId(), receiver.userId(), receiver.payerName());
        }
        limitService.checkPerTransaction(userId, draft.getAmount(), draft.limitCurrency());

        // Screened as a transfer to someone else, not as cash taken out at a branch or ATM.
        var fraudResult = fraudServiceClient.checkTransaction(
                String.valueOf(payment.fromAccountId()), String.valueOf(userId),
                draft.getAmount().doubleValue(), "TRANSFER", screeningCategory(draft));
        if (!fraudResult.getApproved()) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FRAUD_REJECTED",
                    "The payment was declined by our security checks");
        }
        paymentComplianceService.verifyPayeeCompliance(payment.fromAccountId(), payment.payeeName(), payment.destination());

        try {
            if (limitService.requiresHold(userId, draft.getAmount(), draft.limitCurrency())) {
                return complete(draft, key, () -> { }, saved -> { }, transferHoldService::hold);
            }
            return complete(draft, key,
                    () -> withdrawAmountHistogram.record(draft.getAmount().doubleValue()),
                    saved -> paymentComplianceService.notifyProviders(saved.getId(), "WITHDRAWAL",
                            draft.getAmount().doubleValue()), movementCoordinator::execute);
        } catch (InsufficientFundsException refused) {
            throw new CodedProblemException(HttpStatus.BAD_REQUEST, "INSUFFICIENT_FUNDS", refused.getMessage(), refused);
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse transfer(TransferRequest request, Long userId, HttpServletRequest httpRequest) {
        logger.info("Processing transfer for user: {}, from: {}, to: {}, amount: {}",
                   userId, request.getFromAccountId(), request.getToAccountId(), request.getAmount());
        // Before the idempotency lookup, whose fingerprint rounds to two decimals and would hide excess precision.
        requireAmountPrecision(request.getAmount(), null);

        Transaction draft = new Transaction(userId, request.getFromAccountId(), request.getToAccountId(),
                request.getAmount(), Transaction.TransactionType.TRANSFER, request.getDescription());
        if (request.getQuoteId() != null) {
            // Bound before the replay lookup so the idempotency fingerprint covers the quote.
            draft.setFx(request.getQuoteId(), null, null, null, null);
        }
        var existing = recoverLegacyIntent(draft, httpRequest);
        if (existing != null) return existing;
        TransactionClassifier.apply(draft, request.getMerchantCategoryCode(), request.getCategory(), request.getCounterpartyName());
        accountCurrencyClient.requirePayable(request.getFromAccountId(), httpRequest);
        draft.setSourceCurrency(accountCurrencyClient.currencyOf(request.getFromAccountId(), httpRequest));
        requireAmountPrecision(request.getAmount(), draft.getSourceCurrency());
        if (request.getQuoteId() != null) {
            priceFxTransfer(draft, userId, httpRequest);
        }
        limitService.checkPerTransaction(userId, draft.getAmount(), draft.limitCurrency());

        // Fraud check before processing
        var fraudResult = fraudServiceClient.checkTransaction(
                String.valueOf(request.getFromAccountId()), String.valueOf(userId),
                request.getAmount(), "TRANSFER", screeningCategory(draft));
        if (!fraudResult.getApproved()) {
            throw new RuntimeException("Transaction rejected by fraud check: " + fraudResult.getReason());
        }

        paymentComplianceService.verifyTransferCompliance(request.getFromAccountId(), request.getToAccountId());
        if (limitService.requiresHold(userId, draft.getAmount(), draft.limitCurrency())) {
            // Recorded as HELD with no ledger effect; an operator releases it later. Limits are
            // charged when it is released, not now.
            return complete(draft, httpRequest, () -> { }, saved -> { }, transferHoldService::hold);
        }
        return complete(draft, httpRequest,
                () -> transferAmountHistogram.record(request.getAmount().doubleValue()),
                saved -> paymentComplianceService.notifyProviders(saved.getId(), "TRANSFER", request.getAmount()));
    }

    private TransactionResponse recoverLegacyIntent(Transaction draft, HttpServletRequest request) {
        return recoverLegacyIntent(draft, Idempotency.required(request, requireIdempotencyKey));
    }

    private TransactionResponse recoverLegacyIntent(Transaction draft, String key) {
        if (key == null) {
            return null;
        }
        return transactionRepository.findByUserIdAndIdempotencyKey(draft.getUserId(), key)
                .map(existing -> replay(existing, Idempotency.fingerprint(draft))).orElse(null);
    }

    /**
     * Validates the rate lock and records the FX legs on the draft. The quote is consumed later, in the
     * movement's own database transaction (or when the transfer is held), and the ledger settles the
     * two legs in their own currencies.
     */
    private void priceFxTransfer(Transaction draft, Long userId, HttpServletRequest httpRequest) {
        RateLock lock = fxQuoteService.validate(draft.getFxQuoteId(), userId);
        String sourceActual = draft.getSourceCurrency();
        String targetActual = accountCurrencyClient.currencyOf(draft.getToAccountId(), httpRequest);
        if ((sourceActual != null && !sourceActual.equals(lock.sourceCurrency()))
                || (targetActual != null && !targetActual.equals(lock.targetCurrency()))) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_QUOTE_CURRENCY_MISMATCH",
                    "The quote's currencies do not match the accounts' currencies");
        }
        // The raw request amount, before any rounding: 10.005 AUD or 1000.004 JPY is refused, not rounded.
        var converted = FxQuoteService.checkAmount(draft.getAmount(), lock.sourceCurrency(), lock.targetCurrency(),
                lock.rate());
        if (converted.stripTrailingZeros().scale() > 2) {
            // The ledger stores two decimals; a three-decimal target (KWD) cannot be credited exactly.
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_PRECISION",
                    "The converted amount has more decimals than the ledger can settle in " + lock.targetCurrency());
        }
        draft.setFx(lock.id(), lock.rate(), lock.sourceCurrency(), lock.targetCurrency(), converted);
    }

    /**
     * Refuses an amount with more decimals than the source currency allows (two when the currency is unknown).
     * It runs on the raw request value: {@code Transaction}'s constructor rounds to two decimals (HALF_UP), which
     * would otherwise turn 10.005 into 10.01 and 1000.004 into 1000.00 unnoticed.
     */
    private static void requireAmountPrecision(Double raw, String currency) {
        int allowed = currency == null ? 2 : CurrencyMath.exponent(currency);
        // Double.toString gives the shortest text that identifies the double, i.e. what the caller typed.
        if (raw != null && java.math.BigDecimal.valueOf(raw).stripTrailingZeros().scale() > allowed) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "AMOUNT_PRECISION",
                    "Amount has more decimals than " + (currency == null ? "the ledger" : currency) + " allows");
        }
    }

    private TransactionResponse complete(Transaction draft, HttpServletRequest httpRequest, Runnable metrics,
                                         java.util.function.Consumer<Transaction> afterCommit) {
        return complete(draft, httpRequest, metrics, afterCommit, movementCoordinator::execute);
    }

    private TransactionResponse complete(Transaction draft, HttpServletRequest httpRequest, Runnable metrics,
                                         java.util.function.Consumer<Transaction> afterCommit,
                                         java.util.function.UnaryOperator<Transaction> executor) {
        return complete(draft, Idempotency.key(httpRequest), metrics, afterCommit, executor);
    }

    private TransactionResponse complete(Transaction draft, String key, Runnable metrics,
                                         java.util.function.Consumer<Transaction> afterCommit,
                                         java.util.function.UnaryOperator<Transaction> executor) {
        String hash = null;
        if (key != null) {
            hash = Idempotency.fingerprint(draft);
            draft.setIdempotencyKey(key);
            draft.setIdempotencyHash(hash);
            var existing = transactionRepository.findByUserIdAndIdempotencyKey(draft.getUserId(), key);
            if (existing.isPresent()) {
                return replay(existing.get(), hash);
            }
        }
        try {
            Transaction saved = executor.apply(draft);
            metrics.run();
            afterCommit.accept(saved);
            return convertToResponse(saved);
        } catch (IdempotentReplayException raced) {
            // Lost a race with a request carrying the same key: return its result, not "quote already used".
            return replay(awaitSettled(raced.existing()), hash);
        } catch (DataIntegrityViolationException conflict) {
            if (key == null) {
                throw conflict;
            }
            return replay(transactionRepository.findByUserIdAndIdempotencyKey(draft.getUserId(), key)
                    .orElseThrow(() -> conflict), hash);
        }
    }

    /**
     * The racing request's transaction is committed as PENDING before its ledger post finishes. Wait briefly
     * (up to about two seconds) for it to settle so the replay returns the final result; if it has not, the
     * replay answers 503 "requires reconciliation" like any retry of an unresolved movement.
     */
    private Transaction awaitSettled(Transaction existing) {
        Transaction current = existing;
        for (int attempt = 0; attempt < 20 && current.getStatus() == Transaction.TransactionStatus.PENDING; attempt++) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            current = transactionRepository.findById(existing.getId()).orElse(current);
        }
        return current;
    }

    private TransactionResponse replay(Transaction existing, String hash) {
        if (hash == null || !hash.equals(existing.getIdempotencyHash())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key was reused for a different transaction");
        }
        if (existing.getStatus() == Transaction.TransactionStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Movement outcome requires reconciliation");
        }
        return convertToResponse(existing);
    }
    
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TransactionResponse createTransaction(CreateTransactionRequest request, Long userId, HttpServletRequest httpRequest) {
        logger.info("Creating transaction for user: {}, account: {}, type: {}, amount: {}", 
                   userId, request.getAccountId(), request.getType(), request.getAmount());
        
        switch (request.getType()) {
            case "DEPOSIT":
                DepositRequest depositRequest = new DepositRequest();
                depositRequest.setAccountId(request.getAccountId());
                depositRequest.setAmount(request.getAmount());
                depositRequest.setDescription(request.getDescription());
                request.copyClassificationTo(depositRequest);
                return deposit(depositRequest, userId, httpRequest);
                
            case "WITHDRAWAL":
                WithdrawRequest withdrawRequest = new WithdrawRequest();
                withdrawRequest.setAccountId(request.getAccountId());
                withdrawRequest.setAmount(request.getAmount());
                withdrawRequest.setDescription(request.getDescription());
                request.copyClassificationTo(withdrawRequest);
                return withdraw(withdrawRequest, userId, httpRequest);
                
            case "TRANSFER":
                if (request.getToAccountId() == null) {
                    throw new RuntimeException("To account ID is required for transfer transactions");
                }
                TransferRequest transferRequest = new TransferRequest();
                transferRequest.setFromAccountId(request.getAccountId());
                transferRequest.setToAccountId(request.getToAccountId());
                transferRequest.setAmount(request.getAmount());
                transferRequest.setDescription(request.getDescription());
                request.copyClassificationTo(transferRequest);
                return transfer(transferRequest, userId, httpRequest);
                
            default:
                throw new RuntimeException("Invalid transaction type: " + request.getType());
        }
    }

    public TransactionResponse convertToResponse(Transaction transaction) {
        TransactionResponse response = new TransactionResponse(
            transaction.getId(),
            transaction.getUserId(),
            transaction.getFromAccountId(),
            transaction.getToAccountId(),
            transaction.getAmount().doubleValue(),
            transaction.getType(),
            transaction.getDescription(),
            transaction.getStatus(),
            transaction.getCreatedAt(),
            transaction.getProcessedAt()
        );
        String currency = transaction.getSourceCurrency();
        if (currency != null && !currency.isBlank()) {
            response.setCurrency(currency);
        }
        if (transaction.getFxQuoteId() != null && transaction.getFxConvertedAmount() != null) {
            response.withFx(transaction.getFxQuoteId().toString(), transaction.getFxRate().toPlainString(),
                    transaction.getFxSourceCurrency(), transaction.getFxTargetCurrency(),
                    CurrencyMath.format(transaction.getFxConvertedAmount(), transaction.getFxTargetCurrency()));
        }
        response.setCategory(transaction.getCategory() == null
                ? TransactionClassifier.fallback(transaction.getType()) : transaction.getCategory());
        response.setCategorySource(transaction.getCategorySource() == null
                ? Transaction.CategorySource.SYSTEM : transaction.getCategorySource());
        response.setMerchantCategoryCode(transaction.getMerchantCategoryCode());
        response.setCounterpartyName(transaction.getCounterpartyName());
        response.setPaymentRail(transaction.getPaymentRail());
        response.setPayeeDestination(transaction.getPayeeDestination());
        return response;
    }

    private static Predicate like(jakarta.persistence.criteria.CriteriaBuilder builder,
                                  jakarta.persistence.criteria.Expression<String> field, String text) {
        String escaped = text.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return builder.like(builder.lower(field), "%" + escaped + "%", '!');
    }
}
