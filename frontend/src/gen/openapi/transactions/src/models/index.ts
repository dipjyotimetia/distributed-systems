/* tslint:disable */
/* eslint-disable */
/**
 *
 * @export
 * @interface AgentPaymentRequest
 */
export interface AgentPaymentRequest {
    /**
     *
     */
    toAccountId: number;
    /**
     *
     */
    amount: string;
    /**
     *
     */
    currency: string;
    /**
     *
     */
    description?: string | null;
    /**
     * The Temporal workflow id.
     */
    agentRunId: string;
    /**
     *
     */
    confirmationToken?: string | null;
}
/**
 *
 * @export
 * @interface Biller
 */
export interface Biller {
    /**
     *
     */
    code: string;
    /**
     *
     */
    name: string;
}
/**
 *
 * @export
 * @interface CategorySpending
 */
export interface CategorySpending {
    /**
     *
     */
    start: string;
    /**
     * Exclusive.
     */
    end: string;
    /**
     *
     */
    spending: Array<SpendingBucket>;
    /**
     *
     */
    income: Array<SpendingBucket>;
    /**
     *
     */
    internalTransfers: Array<SpendingBucket>;
}
/**
 *
 * @export
 * @interface CreateTransactionRequest
 */
export interface CreateTransactionRequest {
    /**
     *
     */
    accountId: number;
    /**
     *
     */
    toAccountId?: number;
    /**
     *
     */
    type: CreateTransactionRequestTypeEnum;
    /**
     *
     */
    amount: number;
    /**
     *
     */
    currency: string;
    /**
     *
     */
    description?: string;
    /**
     *
     */
    merchantCategoryCode?: string;
    /**
     *
     */
    category?: TransactionCategory;
    /**
     *
     */
    counterpartyName?: string;
}


/**
 * @export
 */
export const CreateTransactionRequestTypeEnum = {
    Deposit: 'DEPOSIT',
    Withdrawal: 'WITHDRAWAL',
    Transfer: 'TRANSFER',
} as const;
export type CreateTransactionRequestTypeEnum = typeof CreateTransactionRequestTypeEnum[keyof typeof CreateTransactionRequestTypeEnum];

/**
 *
 * @export
 * @interface DepositRequest
 */
export interface DepositRequest {
    /**
     *
     */
    accountId: number;
    /**
     *
     */
    amount: number;
    /**
     *
     */
    description?: string;
    /**
     * ISO 18245 merchant category. When set, fraud is screened with this code and it is stored. Four digits.
     */
    merchantCategoryCode?: string;
    /**
     * Customer category. When set, it wins over the merchant code and categorySource is CUSTOMER.
     */
    category?: DepositRequestCategoryEnum;
    /**
     *
     */
    counterpartyName?: string;
}


/**
 * @export
 */
export const DepositRequestCategoryEnum = {
    Income: 'INCOME',
    Transfer: 'TRANSFER',
    Cash: 'CASH',
    Groceries: 'GROCERIES',
    Dining: 'DINING',
    Transport: 'TRANSPORT',
    Travel: 'TRAVEL',
    Utilities: 'UTILITIES',
    Shopping: 'SHOPPING',
    Health: 'HEALTH',
    Entertainment: 'ENTERTAINMENT',
    Education: 'EDUCATION',
    Insurance: 'INSURANCE',
    Fees: 'FEES',
    Other: 'OTHER',
} as const;
export type DepositRequestCategoryEnum = typeof DepositRequestCategoryEnum[keyof typeof DepositRequestCategoryEnum];

/**
 *
 * @export
 * @interface FxQuote
 */
export interface FxQuote {
    /**
     *
     */
    quoteId: string;
    /**
     *
     */
    sourceCurrency: string;
    /**
     *
     */
    targetCurrency: string;
    /**
     * Customer rate (mid less spread). Target amount = source amount * rate, rounded DOWN to the target currency's ISO 4217 minor unit.
     */
    rate: string;
    /**
     *
     */
    midRate: string;
    /**
     *
     */
    spreadBps: string;
    /**
     *
     */
    createdAt: string;
    /**
     *
     */
    expiresAt: string;
    /**
     * Present when the request carried sourceAmount.
     */
    targetAmount?: string;
}
/**
 *
 * @export
 * @interface FxQuoteRequest
 */
export interface FxQuoteRequest {
    /**
     *
     */
    sourceCurrency: string;
    /**
     *
     */
    targetCurrency: string;
    /**
     * Optional. When given, the response includes the indicative targetAmount.
     */
    sourceAmount?: string;
}
/**
 *
 * @export
 * @interface HeldAiIndicator
 */
export interface HeldAiIndicator {
    /**
     *
     */
    code: string;
    /**
     *
     */
    detail: string;
}
/**
 * HeldAiReviewRequest plus transactionId and the timestamps.
 * @export
 * @interface HeldAiReview
 */
export interface HeldAiReview {
    /**
     *
     */
    transactionId: number;
    /**
     *
     */
    riskLevel: HeldAiReviewRiskLevelEnum;
    /**
     *
     */
    recommendation: HeldAiReviewRecommendationEnum;
    /**
     *
     */
    summary: string;
    /**
     *
     */
    indicators: Array<HeldAiIndicator>;
    /**
     *
     */
    model?: string | null;
    /**
     *
     */
    promptVersion?: string | null;
    /**
     *
     */
    workflowId: string;
    /**
     *
     */
    createdAt: string;
    /**
     *
     */
    updatedAt: string;
}


/**
 * @export
 */
export const HeldAiReviewRiskLevelEnum = {
    Low: 'LOW',
    Medium: 'MEDIUM',
    High: 'HIGH',
} as const;
export type HeldAiReviewRiskLevelEnum = typeof HeldAiReviewRiskLevelEnum[keyof typeof HeldAiReviewRiskLevelEnum];

/**
 * @export
 */
export const HeldAiReviewRecommendationEnum = {
    Release: 'RELEASE',
    Reject: 'REJECT',
    Escalate: 'ESCALATE',
} as const;
export type HeldAiReviewRecommendationEnum = typeof HeldAiReviewRecommendationEnum[keyof typeof HeldAiReviewRecommendationEnum];

/**
 *
 * @export
 * @interface HeldAiReviewRequest
 */
export interface HeldAiReviewRequest {
    /**
     *
     */
    riskLevel: HeldAiReviewRequestRiskLevelEnum;
    /**
     *
     */
    recommendation: HeldAiReviewRequestRecommendationEnum;
    /**
     *
     */
    summary: string;
    /**
     *
     */
    indicators: Array<HeldAiIndicator>;
    /**
     *
     */
    model?: string | null;
    /**
     *
     */
    promptVersion?: string | null;
    /**
     *
     */
    workflowId: string;
}


/**
 * @export
 */
export const HeldAiReviewRequestRiskLevelEnum = {
    Low: 'LOW',
    Medium: 'MEDIUM',
    High: 'HIGH',
} as const;
export type HeldAiReviewRequestRiskLevelEnum = typeof HeldAiReviewRequestRiskLevelEnum[keyof typeof HeldAiReviewRequestRiskLevelEnum];

/**
 * @export
 */
export const HeldAiReviewRequestRecommendationEnum = {
    Release: 'RELEASE',
    Reject: 'REJECT',
    Escalate: 'ESCALATE',
} as const;
export type HeldAiReviewRequestRecommendationEnum = typeof HeldAiReviewRequestRecommendationEnum[keyof typeof HeldAiReviewRequestRecommendationEnum];

/**
 *
 * @export
 * @interface HeldAiReviewSummary
 */
export interface HeldAiReviewSummary {
    /**
     *
     */
    riskLevel: HeldAiReviewSummaryRiskLevelEnum;
    /**
     *
     */
    recommendation: HeldAiReviewSummaryRecommendationEnum;
    /**
     *
     */
    updatedAt: string;
}


/**
 * @export
 */
export const HeldAiReviewSummaryRiskLevelEnum = {
    Low: 'LOW',
    Medium: 'MEDIUM',
    High: 'HIGH',
} as const;
export type HeldAiReviewSummaryRiskLevelEnum = typeof HeldAiReviewSummaryRiskLevelEnum[keyof typeof HeldAiReviewSummaryRiskLevelEnum];

/**
 * @export
 */
export const HeldAiReviewSummaryRecommendationEnum = {
    Release: 'RELEASE',
    Reject: 'REJECT',
    Escalate: 'ESCALATE',
} as const;
export type HeldAiReviewSummaryRecommendationEnum = typeof HeldAiReviewSummaryRecommendationEnum[keyof typeof HeldAiReviewSummaryRecommendationEnum];

/**
 *
 * @export
 * @interface HeldCustomerStats
 */
export interface HeldCustomerStats {
    /**
     *
     */
    lookbackDays: number;
    /**
     *
     */
    completedCount: number;
    /**
     *
     */
    completedTotal: string;
    /**
     *
     */
    medianAmount?: string | null;
    /**
     *
     */
    maxAmount?: string | null;
    /**
     * HELD transactions of this customer in the lookback window, excluding this one.
     */
    heldCount: number;
    /**
     *
     */
    cancelledCount: number;
    /**
     *
     */
    last24hCount: number;
    /**
     *
     */
    last24hTotal: string;
    /**
     * Completed transfers by this customer to the same destination account.
     */
    payeePriorTransfers: number;
    /**
     * Days since the customer's first transaction.
     */
    accountAgeDays?: number | null;
}
/**
 *
 * @export
 * @interface HeldReviewContext
 */
export interface HeldReviewContext {
    /**
     *
     */
    transaction: TransactionResponse;
    /**
     *
     */
    customerStats: HeldCustomerStats;
}
/**
 *
 * @export
 * @interface HeldTransferList
 */
export interface HeldTransferList {
    /**
     *
     */
    items: Array<HeldTransferListItem>;
    /**
     * Pass as beforeId to fetch the next page; null on the last page.
     */
    nextBeforeId?: number | null;
}
/**
 *
 * @export
 * @interface HeldTransferListItem
 */
export interface HeldTransferListItem {
    /**
     *
     */
    transaction: TransactionResponse;
    /**
     *
     */
    aiReview?: HeldAiReviewSummary | null;
}
/**
 * Present when the ledger rejects a confirmed insufficient balance.
 * @export
 * @interface InsufficientFunds
 */
export interface InsufficientFunds {
    /**
     *
     */
    code: InsufficientFundsCodeEnum;
    /**
     *
     */
    message: string;
}


/**
 * @export
 */
export const InsufficientFundsCodeEnum = {
    InsufficientFunds: 'INSUFFICIENT_FUNDS',
} as const;
export type InsufficientFundsCodeEnum = typeof InsufficientFundsCodeEnum[keyof typeof InsufficientFundsCodeEnum];

/**
 *
 * @export
 * @interface Mandate
 */
export interface Mandate {
    /**
     *
     */
    id: string;
    /**
     *
     */
    fromAccountId: number;
    /**
     *
     */
    payeeAccountIds: Array<number>;
    /**
     *
     */
    currency: string;
    /**
     *
     */
    maxAmountPerPayment: string;
    /**
     *
     */
    maxTotalAmount: string;
    /**
     *
     */
    maxUses: number;
    /**
     *
     */
    stepUpThreshold?: string | null;
    /**
     *
     */
    validUntil: string;
    /**
     *
     */
    purpose: string;
    /**
     * An ACTIVE mandate past validUntil is reported as EXPIRED.
     */
    status: MandateStatusEnum;
    /**
     *
     */
    usedAmount: string;
    /**
     *
     */
    usedCount: number;
    /**
     *
     */
    remainingAmount: string;
    /**
     *
     */
    createdAt: string;
    /**
     *
     */
    revokedAt?: string | null;
}


/**
 * @export
 */
export const MandateStatusEnum = {
    Active: 'ACTIVE',
    Revoked: 'REVOKED',
    Exhausted: 'EXHAUSTED',
    Expired: 'EXPIRED',
} as const;
export type MandateStatusEnum = typeof MandateStatusEnum[keyof typeof MandateStatusEnum];

/**
 *
 * @export
 * @interface MandateConfirmation
 */
export interface MandateConfirmation {
    /**
     *
     */
    confirmationToken: string;
    /**
     * Five minutes after issue.
     */
    expiresAt: string;
}
/**
 *
 * @export
 * @interface MandateConfirmationRequest
 */
export interface MandateConfirmationRequest {
    /**
     *
     */
    toAccountId: number;
    /**
     *
     */
    amount: string;
    /**
     *
     */
    agentRunId: string;
}
/**
 *
 * @export
 * @interface MandateCreateRequest
 */
export interface MandateCreateRequest {
    /**
     *
     */
    fromAccountId: number;
    /**
     *
     */
    payeeAccountIds: Array<number>;
    /**
     * ISO 4217. Must be the currency of fromAccountId.
     */
    currency: string;
    /**
     * Decimal string, greater than 0, at most 4 decimals.
     */
    maxAmountPerPayment: string;
    /**
     * Decimal string, at least maxAmountPerPayment.
     */
    maxTotalAmount: string;
    /**
     *
     */
    maxUses: number;
    /**
     * Decimal string, at least 0. Payments above it need customer confirmation. Null means never.
     */
    stepUpThreshold?: string | null;
    /**
     * In the future and at most 366 days ahead.
     */
    validUntil: string;
    /**
     *
     */
    purpose: string;
}
/**
 *
 * @export
 * @interface MandatePayment
 */
export interface MandatePayment {
    /**
     *
     */
    transactionId: number;
    /**
     *
     */
    toAccountId: number;
    /**
     *
     */
    amount: string;
    /**
     *
     */
    agentRunId: string;
    /**
     *
     */
    createdAt: string;
}
/**
 *
 * @export
 * @interface MovementError
 */
export interface MovementError {
    /**
     * Stable machine-readable error code.
     */
    code: string;
    /**
     *
     */
    message?: string;
}
/**
 * Supply only toAccountId for DEPOSIT, only fromAccountId for WITHDRAWAL, and two distinct account IDs for TRANSFER. The caller must own the source account, or the destination for a deposit.
 *
 * @export
 * @interface MovementIntent
 */
export interface MovementIntent {
    /**
     *
     */
    type: MovementIntentTypeEnum;
    /**
     *
     */
    fromAccountId?: number;
    /**
     *
     */
    toAccountId?: number;
    /**
     *
     */
    money: MovementMoney;
    /**
     *
     */
    description?: string;
}


/**
 * @export
 */
export const MovementIntentTypeEnum = {
    Deposit: 'DEPOSIT',
    Withdrawal: 'WITHDRAWAL',
    Transfer: 'TRANSFER',
} as const;
export type MovementIntentTypeEnum = typeof MovementIntentTypeEnum[keyof typeof MovementIntentTypeEnum];

/**
 *
 * @export
 * @interface MovementMoney
 */
export interface MovementMoney {
    /**
     * Supported account currency as an ISO 4217 code.
     */
    currency: string;
    /**
     * Positive exact amount within the supported currency scale. Excess precision is rejected.
     */
    amount: string;
}
/**
 *
 * @export
 * @interface MovementOutcome
 */
export interface MovementOutcome {
    /**
     *
     */
    id: string;
    /**
     * POSTED requires durable account posting. REJECTED requires confirmation that no posting occurred and any hold was released.
     *
     */
    status: MovementOutcomeStatusEnum;
    /**
     * Machine-readable reason for a pending or rejected outcome. Pending: SCREENING_UNAVAILABLE, LEDGER_UNRESOLVED, LIMIT_BUSY (the customer's limit check will be retried shortly). Rejected: FRAUD_REJECTED, ACCOUNT_NOT_FOUND, ACCOUNT_INACTIVE, CURRENCY_MISMATCH, INSUFFICIENT_AVAILABLE_FUNDS, CREDIT_CARD_PURCHASES_ONLY, LIMIT_EXCEEDED_PER_TRANSACTION, LIMIT_EXCEEDED_DAILY, LIMIT_EXCEEDED_VELOCITY and LIMIT_CURRENCY_UNSUPPORTED.
     *
     */
    reasonCode?: string;
    /**
     *
     */
    createdAt: string;
    /**
     *
     */
    updatedAt: string;
}


/**
 * @export
 */
export const MovementOutcomeStatusEnum = {
    Pending: 'PENDING',
    Posted: 'POSTED',
    Rejected: 'REJECTED',
} as const;
export type MovementOutcomeStatusEnum = typeof MovementOutcomeStatusEnum[keyof typeof MovementOutcomeStatusEnum];

/**
 *
 * @export
 * @interface Payee
 */
export interface Payee {
    /**
     *
     */
    id: string;
    /**
     *
     */
    rail: PaymentRail;
    /**
     *
     */
    name: string;
    /**
     * Display text of where the money goes.
     */
    destination: string;
    /**
     *
     */
    bsb?: string | null;
    /**
     *
     */
    accountNumber?: string | null;
    /**
     * Lower-case email, +614 mobile or 11-digit ABN.
     */
    payId?: string | null;
    /**
     *
     */
    billerCode?: string | null;
    /**
     *
     */
    crn?: string | null;
    /**
     *
     */
    createdAt: string;
}


/**
 *
 * @export
 * @interface PayeeCreateRequest
 */
export interface PayeeCreateRequest {
    /**
     *
     */
    rail: PaymentRail;
    /**
     *
     */
    name?: string;
    /**
     *
     */
    bsb?: string;
    /**
     *
     */
    accountNumber?: string;
    /**
     *
     */
    payId?: string;
    /**
     *
     */
    billerCode?: string;
    /**
     * BPAY customer reference number, ending in a Mod 10 check digit.
     */
    crn?: string;
}


/**
 *
 * @export
 * @interface PayeeNameCheck
 */
export interface PayeeNameCheck {
    /**
     *
     */
    result: PayeeNameCheckResultEnum;
    /**
     * The name on the account, for CLOSE_MATCH only.
     */
    accountName?: string | null;
}


/**
 * @export
 */
export const PayeeNameCheckResultEnum = {
    Match: 'MATCH',
    CloseMatch: 'CLOSE_MATCH',
    NoMatch: 'NO_MATCH',
    Unavailable: 'UNAVAILABLE',
} as const;
export type PayeeNameCheckResultEnum = typeof PayeeNameCheckResultEnum[keyof typeof PayeeNameCheckResultEnum];

/**
 *
 * @export
 * @interface PayeeNameCheckRequest
 */
export interface PayeeNameCheckRequest {
    /**
     *
     */
    name: string;
    /**
     *
     */
    bsb: string;
    /**
     *
     */
    accountNumber: string;
}
/**
 *
 * @export
 * @interface PayeePaymentRequest
 */
export interface PayeePaymentRequest {
    /**
     *
     */
    fromAccountId: number;
    /**
     *
     */
    payeeId: string;
    /**
     * Australian dollars, at most two decimals.
     */
    amount: string;
    /**
     * Message to the payee. At most 18 characters for ACCOUNT and 280 for PAYID; not allowed for BPAY.
     */
    reference?: string;
}

/**
 * Monthly and quarterly payments keep the start's day of the month, or the last day of a shorter month.
 * @export
 */
export const PaymentFrequency = {
    Once: 'ONCE',
    Weekly: 'WEEKLY',
    Fortnightly: 'FORTNIGHTLY',
    Monthly: 'MONTHLY',
    Quarterly: 'QUARTERLY',
} as const;
export type PaymentFrequency = typeof PaymentFrequency[keyof typeof PaymentFrequency];


/**
 * How the payee is addressed. ACCOUNT is BSB and account number.
 * @export
 */
export const PaymentRail = {
    Account: 'ACCOUNT',
    Payid: 'PAYID',
    Bpay: 'BPAY',
} as const;
export type PaymentRail = typeof PaymentRail[keyof typeof PaymentRail];

/**
 *
 * @export
 * @interface Problem
 */
export interface Problem {
    [key: string]: any | any;
    /**
     *
     */
    type?: string;
    /**
     *
     */
    title?: string;
    /**
     *
     */
    status?: number;
    /**
     *
     */
    detail?: string;
    /**
     * Stable machine-readable error code.
     */
    code: string;
    /**
     *
     */
    limit?: ProblemLimitEnum;
    /**
     *
     */
    limitValue?: string;
    /**
     *
     */
    used?: string;
    /**
     *
     */
    requested?: string;
    /**
     *
     */
    currency?: string;
}


/**
 * @export
 */
export const ProblemLimitEnum = {
    PerTransaction: 'PER_TRANSACTION',
    Daily: 'DAILY',
    Velocity: 'VELOCITY',
} as const;
export type ProblemLimitEnum = typeof ProblemLimitEnum[keyof typeof ProblemLimitEnum];

/**
 * @type Rejection
 * Confirmed insufficient funds, or a validation field map. Fraud and other rejections use HTTP 400 with an empty body and are not this schema.
 * @export
 */
export type Rejection = InsufficientFunds | { [key: string]: string; };
/**
 *
 * @export
 * @interface ScheduledPayment
 */
export interface ScheduledPayment {
    /**
     *
     */
    id: string;
    /**
     *
     */
    fromAccountId: number;
    /**
     *
     */
    payeeId: string;
    /**
     *
     */
    rail: PaymentRail;
    /**
     *
     */
    payeeName: string;
    /**
     *
     */
    payeeDestination: string;
    /**
     *
     */
    amount: string;
    /**
     *
     */
    reference?: string | null;
    /**
     *
     */
    frequency: PaymentFrequency;
    /**
     *
     */
    startDate: string;
    /**
     *
     */
    endDate?: string | null;
    /**
     * Null once finished or cancelled.
     */
    nextDate?: string | null;
    /**
     *
     */
    status: ScheduledPaymentStatusEnum;
    /**
     *
     */
    lastRun?: ScheduledPaymentRun;
}


/**
 * @export
 */
export const ScheduledPaymentStatusEnum = {
    Active: 'ACTIVE',
    Finished: 'FINISHED',
    Cancelled: 'CANCELLED',
} as const;
export type ScheduledPaymentStatusEnum = typeof ScheduledPaymentStatusEnum[keyof typeof ScheduledPaymentStatusEnum];

/**
 *
 * @export
 * @interface ScheduledPaymentRequest
 */
export interface ScheduledPaymentRequest {
    /**
     *
     */
    fromAccountId: number;
    /**
     *
     */
    payeeId: string;
    /**
     * Australian dollars, at most two decimals.
     */
    amount: string;
    /**
     * As in PayeePaymentRequest.
     */
    reference?: string;
    /**
     *
     */
    frequency: PaymentFrequency;
    /**
     * First payment, from today to a year from now.
     */
    startDate: string;
    /**
     * No payment is made after this date. Not allowed for ONCE.
     */
    endDate?: string;
}


/**
 * The newest payment attempted. Absent before the first.
 * @export
 * @interface ScheduledPaymentRun
 */
export interface ScheduledPaymentRun {
    /**
     *
     */
    date: string;
    /**
     *
     */
    outcome: ScheduledPaymentRunOutcomeEnum;
    /**
     *
     */
    transactionId?: number | null;
    /**
     *
     */
    failureCode?: string | null;
    /**
     * Why the payment was refused, worded for the customer.
     */
    failureDetail?: string | null;
}


/**
 * @export
 */
export const ScheduledPaymentRunOutcomeEnum = {
    Paid: 'PAID',
    UnderReview: 'UNDER_REVIEW',
    Failed: 'FAILED',
} as const;
export type ScheduledPaymentRunOutcomeEnum = typeof ScheduledPaymentRunOutcomeEnum[keyof typeof ScheduledPaymentRunOutcomeEnum];

/**
 *
 * @export
 * @interface SpendingBucket
 */
export interface SpendingBucket {
    /**
     *
     */
    category: TransactionCategory;
    /**
     * ISO 4217. Rows with no recorded currency use the limit currency.
     */
    currency: string;
    /**
     *
     */
    count: number;
    /**
     * Decimal string at scale 2. Not summed across currencies.
     */
    total: string;
}



/**
 *
 * @export
 */
export const TransactionCategory = {
    Income: 'INCOME',
    Transfer: 'TRANSFER',
    Cash: 'CASH',
    Groceries: 'GROCERIES',
    Dining: 'DINING',
    Transport: 'TRANSPORT',
    Travel: 'TRAVEL',
    Utilities: 'UTILITIES',
    Shopping: 'SHOPPING',
    Health: 'HEALTH',
    Entertainment: 'ENTERTAINMENT',
    Education: 'EDUCATION',
    Insurance: 'INSURANCE',
    Fees: 'FEES',
    Other: 'OTHER',
} as const;
export type TransactionCategory = typeof TransactionCategory[keyof typeof TransactionCategory];

/**
 *
 * @export
 * @interface TransactionCategoryUpdate
 */
export interface TransactionCategoryUpdate {
    /**
     *
     */
    category: TransactionCategory;
}


/**
 * @type TransactionListOrPage
 * Transaction array, or a transaction page when page or size is supplied
 * @export
 */
export type TransactionListOrPage = Array<TransactionResponse> | TransactionPage;
/**
 *
 * @export
 * @interface TransactionPage
 */
export interface TransactionPage {
    /**
     *
     */
    content: Array<TransactionResponse>;
    /**
     *
     */
    pageable: object;
    /**
     *
     */
    sort: object;
    /**
     *
     */
    last: boolean;
    /**
     *
     */
    first: boolean;
    /**
     *
     */
    empty: boolean;
    /**
     *
     */
    totalPages: number;
    /**
     *
     */
    totalElements: number;
    /**
     *
     */
    size: number;
    /**
     *
     */
    number: number;
    /**
     *
     */
    numberOfElements: number;
}
/**
 *
 * @export
 * @interface TransactionResponse
 */
export interface TransactionResponse {
    /**
     *
     */
    id?: number;
    /**
     *
     */
    userId?: number;
    /**
     *
     */
    fromAccountId?: number | null;
    /**
     *
     */
    toAccountId?: number | null;
    /**
     *
     */
    amount?: number;
    /**
     * ISO 4217 currency of amount. Null when the transaction was stored before the currency was recorded.
     */
    currency?: string | null;
    /**
     *
     */
    type?: string;
    /**
     * PENDING, COMPLETED, FAILED, CANCELLED or HELD. HELD means a large transfer or withdrawal is waiting for an operator; no money has moved.
     *
     */
    status?: string;
    /**
     * When the transaction was requested, as a UTC date and time with no zone suffix.
     */
    createdAt?: string;
    /**
     *
     */
    processedAt?: string;
    /**
     *
     */
    timestamp?: string;
    /**
     * Cross-currency transfers only. The quote the transfer consumed.
     */
    fxQuoteId?: string | null;
    /**
     * Cross-currency transfers only. The applied customer rate (target per one unit of source).
     */
    fxRate?: string | null;
    /**
     * Cross-currency transfers only. Currency of amount, the debit leg.
     */
    fxSourceCurrency?: string | null;
    /**
     * Cross-currency transfers only. Currency of the destination account.
     */
    fxTargetCurrency?: string | null;
    /**
     * Cross-currency transfers only. Exact decimal credited to the destination account in fxTargetCurrency.
     */
    fxConvertedAmount?: string | null;
    /**
     *
     */
    description?: string | null;
    /**
     * Spending category. Defaults from the merchant category code, or from the transaction type when no code was sent.
     */
    category?: TransactionResponseCategoryEnum;
    /**
     * ISO 18245 code the caller sent. Absent when the server used its fraud default and did not store that default.
     */
    merchantCategoryCode?: string | null;
    /**
     *
     */
    counterpartyName?: string | null;
    /**
     * CUSTOMER after a recategorisation or when the create request named a category.
     */
    categorySource?: TransactionResponseCategorySourceEnum;
    /**
     * ACCOUNT, PAYID or BPAY for a payment to a saved payee, otherwise null.
     */
    paymentRail?: string | null;
    /**
     * Where a payment to a saved payee went, as it was when the payment was made.
     */
    payeeDestination?: string | null;
}


/**
 * @export
 */
export const TransactionResponseCategoryEnum = {
    Income: 'INCOME',
    Transfer: 'TRANSFER',
    Cash: 'CASH',
    Groceries: 'GROCERIES',
    Dining: 'DINING',
    Transport: 'TRANSPORT',
    Travel: 'TRAVEL',
    Utilities: 'UTILITIES',
    Shopping: 'SHOPPING',
    Health: 'HEALTH',
    Entertainment: 'ENTERTAINMENT',
    Education: 'EDUCATION',
    Insurance: 'INSURANCE',
    Fees: 'FEES',
    Other: 'OTHER',
} as const;
export type TransactionResponseCategoryEnum = typeof TransactionResponseCategoryEnum[keyof typeof TransactionResponseCategoryEnum];

/**
 * @export
 */
export const TransactionResponseCategorySourceEnum = {
    System: 'SYSTEM',
    Customer: 'CUSTOMER',
} as const;
export type TransactionResponseCategorySourceEnum = typeof TransactionResponseCategorySourceEnum[keyof typeof TransactionResponseCategorySourceEnum];

/**
 *
 * @export
 * @interface TransactionSummary
 */
export interface TransactionSummary {
    /**
     *
     */
    totalTransactions?: number;
    /**
     *
     */
    totalDeposits?: number;
    /**
     *
     */
    totalWithdrawals?: number;
    /**
     *
     */
    totalTransfers?: number;
    /**
     *
     */
    pendingTransactions?: number;
    /**
     *
     */
    completedTransactions?: number;
    /**
     *
     */
    failedTransactions?: number;
    /**
     *
     */
    transactionsByType?: { [key: string]: number; };
    /**
     *
     */
    transactionsByStatus?: { [key: string]: number; };
}
/**
 *
 * @export
 * @interface TransferRequest
 */
export interface TransferRequest {
    /**
     *
     */
    fromAccountId: number;
    /**
     *
     */
    toAccountId: number;
    /**
     *
     */
    amount: number;
    /**
     *
     */
    description?: string;
    /**
     * FX rate lock for a transfer between accounts in different currencies. Required for those; a cross-currency transfer without it is refused with CROSS_CURRENCY_UNSUPPORTED. The quote must be the caller's own, unexpired and unused (FX_QUOTE_NOT_FOUND, FX_QUOTE_EXPIRED, FX_QUOTE_ALREADY_USED) and match the accounts' currencies (FX_QUOTE_CURRENCY_MISMATCH). It is consumed atomically with the movement, or when the transfer is held for review, and single use. The destination is credited the quoted converted amount in its own currency.
     *
     */
    quoteId?: string;
    /**
     * ISO 18245 merchant category. When set, fraud is screened with this code and it is stored.
     */
    merchantCategoryCode?: string;
    /**
     *
     */
    category?: TransactionCategory;
    /**
     *
     */
    counterpartyName?: string;
}


/**
 *
 * @export
 * @interface WithdrawRequest
 */
export interface WithdrawRequest {
    /**
     *
     */
    accountId: number;
    /**
     *
     */
    amount: number;
    /**
     *
     */
    description?: string;
    /**
     * ISO 18245 merchant category. When set, fraud is screened with this code and it is stored.
     */
    merchantCategoryCode?: string;
    /**
     *
     */
    category?: TransactionCategory;
    /**
     *
     */
    counterpartyName?: string;
}
