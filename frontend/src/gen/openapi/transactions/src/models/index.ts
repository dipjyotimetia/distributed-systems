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
     * @type {number}
     * @memberof AgentPaymentRequest
     */
    toAccountId: number;
    /**
     *
     * @type {string}
     * @memberof AgentPaymentRequest
     */
    amount: string;
    /**
     *
     * @type {string}
     * @memberof AgentPaymentRequest
     */
    currency: string;
    /**
     *
     * @type {string}
     * @memberof AgentPaymentRequest
     */
    description?: string | null;
    /**
     * The Temporal workflow id.
     * @type {string}
     * @memberof AgentPaymentRequest
     */
    agentRunId: string;
    /**
     *
     * @type {string}
     * @memberof AgentPaymentRequest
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
     * @type {string}
     * @memberof Biller
     */
    code: string;
    /**
     *
     * @type {string}
     * @memberof Biller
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
     * @type {string}
     * @memberof CategorySpending
     */
    start: string;
    /**
     * Exclusive.
     * @type {string}
     * @memberof CategorySpending
     */
    end: string;
    /**
     *
     * @type {Array<SpendingBucket>}
     * @memberof CategorySpending
     */
    spending: Array<SpendingBucket>;
    /**
     *
     * @type {Array<SpendingBucket>}
     * @memberof CategorySpending
     */
    income: Array<SpendingBucket>;
    /**
     *
     * @type {Array<SpendingBucket>}
     * @memberof CategorySpending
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
     * @type {number}
     * @memberof CreateTransactionRequest
     */
    accountId: number;
    /**
     *
     * @type {number}
     * @memberof CreateTransactionRequest
     */
    toAccountId?: number;
    /**
     *
     * @type {string}
     * @memberof CreateTransactionRequest
     */
    type: CreateTransactionRequestTypeEnum;
    /**
     *
     * @type {number}
     * @memberof CreateTransactionRequest
     */
    amount: number;
    /**
     *
     * @type {string}
     * @memberof CreateTransactionRequest
     */
    currency: string;
    /**
     *
     * @type {string}
     * @memberof CreateTransactionRequest
     */
    description?: string;
    /**
     *
     * @type {string}
     * @memberof CreateTransactionRequest
     */
    merchantCategoryCode?: string;
    /**
     *
     * @type {TransactionCategory}
     * @memberof CreateTransactionRequest
     */
    category?: TransactionCategory;
    /**
     *
     * @type {string}
     * @memberof CreateTransactionRequest
     */
    counterpartyName?: string;
}


/**
 * @export
 */
export const CreateTransactionRequestTypeEnum = {
    Deposit: 'DEPOSIT',
    Withdrawal: 'WITHDRAWAL',
    Transfer: 'TRANSFER'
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
     * @type {number}
     * @memberof DepositRequest
     */
    accountId: number;
    /**
     *
     * @type {number}
     * @memberof DepositRequest
     */
    amount: number;
    /**
     *
     * @type {string}
     * @memberof DepositRequest
     */
    description?: string;
    /**
     * ISO 18245 merchant category. When set, fraud is screened with this code and it is stored. Four digits.
     * @type {string}
     * @memberof DepositRequest
     */
    merchantCategoryCode?: string;
    /**
     * Customer category. When set, it wins over the merchant code and categorySource is CUSTOMER.
     * @type {string}
     * @memberof DepositRequest
     */
    category?: DepositRequestCategoryEnum;
    /**
     *
     * @type {string}
     * @memberof DepositRequest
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
    Other: 'OTHER'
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
     * @type {string}
     * @memberof FxQuote
     */
    quoteId: string;
    /**
     *
     * @type {string}
     * @memberof FxQuote
     */
    sourceCurrency: string;
    /**
     *
     * @type {string}
     * @memberof FxQuote
     */
    targetCurrency: string;
    /**
     * Customer rate (mid less spread). Target amount = source amount * rate, rounded DOWN to the target currency's ISO 4217 minor unit.
     * @type {string}
     * @memberof FxQuote
     */
    rate: string;
    /**
     *
     * @type {string}
     * @memberof FxQuote
     */
    midRate: string;
    /**
     *
     * @type {string}
     * @memberof FxQuote
     */
    spreadBps: string;
    /**
     *
     * @type {string}
     * @memberof FxQuote
     */
    createdAt: string;
    /**
     *
     * @type {string}
     * @memberof FxQuote
     */
    expiresAt: string;
    /**
     * Present when the request carried sourceAmount.
     * @type {string}
     * @memberof FxQuote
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
     * @type {string}
     * @memberof FxQuoteRequest
     */
    sourceCurrency: string;
    /**
     *
     * @type {string}
     * @memberof FxQuoteRequest
     */
    targetCurrency: string;
    /**
     * Optional. When given, the response includes the indicative targetAmount.
     * @type {string}
     * @memberof FxQuoteRequest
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
     * @type {string}
     * @memberof HeldAiIndicator
     */
    code: string;
    /**
     *
     * @type {string}
     * @memberof HeldAiIndicator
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
     * @type {number}
     * @memberof HeldAiReview
     */
    transactionId: number;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    riskLevel: HeldAiReviewRiskLevelEnum;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    recommendation: HeldAiReviewRecommendationEnum;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    summary: string;
    /**
     *
     * @type {Array<HeldAiIndicator>}
     * @memberof HeldAiReview
     */
    indicators: Array<HeldAiIndicator>;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    model?: string | null;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    promptVersion?: string | null;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    workflowId: string;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    createdAt: string;
    /**
     *
     * @type {string}
     * @memberof HeldAiReview
     */
    updatedAt: string;
}


/**
 * @export
 */
export const HeldAiReviewRiskLevelEnum = {
    Low: 'LOW',
    Medium: 'MEDIUM',
    High: 'HIGH'
} as const;
export type HeldAiReviewRiskLevelEnum = typeof HeldAiReviewRiskLevelEnum[keyof typeof HeldAiReviewRiskLevelEnum];

/**
 * @export
 */
export const HeldAiReviewRecommendationEnum = {
    Release: 'RELEASE',
    Reject: 'REJECT',
    Escalate: 'ESCALATE'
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
     * @type {string}
     * @memberof HeldAiReviewRequest
     */
    riskLevel: HeldAiReviewRequestRiskLevelEnum;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewRequest
     */
    recommendation: HeldAiReviewRequestRecommendationEnum;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewRequest
     */
    summary: string;
    /**
     *
     * @type {Array<HeldAiIndicator>}
     * @memberof HeldAiReviewRequest
     */
    indicators: Array<HeldAiIndicator>;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewRequest
     */
    model?: string | null;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewRequest
     */
    promptVersion?: string | null;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewRequest
     */
    workflowId: string;
}


/**
 * @export
 */
export const HeldAiReviewRequestRiskLevelEnum = {
    Low: 'LOW',
    Medium: 'MEDIUM',
    High: 'HIGH'
} as const;
export type HeldAiReviewRequestRiskLevelEnum = typeof HeldAiReviewRequestRiskLevelEnum[keyof typeof HeldAiReviewRequestRiskLevelEnum];

/**
 * @export
 */
export const HeldAiReviewRequestRecommendationEnum = {
    Release: 'RELEASE',
    Reject: 'REJECT',
    Escalate: 'ESCALATE'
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
     * @type {string}
     * @memberof HeldAiReviewSummary
     */
    riskLevel: HeldAiReviewSummaryRiskLevelEnum;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewSummary
     */
    recommendation: HeldAiReviewSummaryRecommendationEnum;
    /**
     *
     * @type {string}
     * @memberof HeldAiReviewSummary
     */
    updatedAt: string;
}


/**
 * @export
 */
export const HeldAiReviewSummaryRiskLevelEnum = {
    Low: 'LOW',
    Medium: 'MEDIUM',
    High: 'HIGH'
} as const;
export type HeldAiReviewSummaryRiskLevelEnum = typeof HeldAiReviewSummaryRiskLevelEnum[keyof typeof HeldAiReviewSummaryRiskLevelEnum];

/**
 * @export
 */
export const HeldAiReviewSummaryRecommendationEnum = {
    Release: 'RELEASE',
    Reject: 'REJECT',
    Escalate: 'ESCALATE'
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
     * @type {number}
     * @memberof HeldCustomerStats
     */
    lookbackDays: number;
    /**
     *
     * @type {number}
     * @memberof HeldCustomerStats
     */
    completedCount: number;
    /**
     *
     * @type {string}
     * @memberof HeldCustomerStats
     */
    completedTotal: string;
    /**
     *
     * @type {string}
     * @memberof HeldCustomerStats
     */
    medianAmount?: string | null;
    /**
     *
     * @type {string}
     * @memberof HeldCustomerStats
     */
    maxAmount?: string | null;
    /**
     * HELD transactions of this customer in the lookback window, excluding this one.
     * @type {number}
     * @memberof HeldCustomerStats
     */
    heldCount: number;
    /**
     *
     * @type {number}
     * @memberof HeldCustomerStats
     */
    cancelledCount: number;
    /**
     *
     * @type {number}
     * @memberof HeldCustomerStats
     */
    last24hCount: number;
    /**
     *
     * @type {string}
     * @memberof HeldCustomerStats
     */
    last24hTotal: string;
    /**
     * Completed transfers by this customer to the same destination account.
     * @type {number}
     * @memberof HeldCustomerStats
     */
    payeePriorTransfers: number;
    /**
     * Days since the customer's first transaction.
     * @type {number}
     * @memberof HeldCustomerStats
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
     * @type {TransactionResponse}
     * @memberof HeldReviewContext
     */
    transaction: TransactionResponse;
    /**
     *
     * @type {HeldCustomerStats}
     * @memberof HeldReviewContext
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
     * @type {Array<HeldTransferListItem>}
     * @memberof HeldTransferList
     */
    items: Array<HeldTransferListItem>;
    /**
     * Pass as beforeId to fetch the next page; null on the last page.
     * @type {number}
     * @memberof HeldTransferList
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
     * @type {TransactionResponse}
     * @memberof HeldTransferListItem
     */
    transaction: TransactionResponse;
    /**
     *
     * @type {HeldAiReviewSummary}
     * @memberof HeldTransferListItem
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
     * @type {string}
     * @memberof InsufficientFunds
     */
    code: InsufficientFundsCodeEnum;
    /**
     *
     * @type {string}
     * @memberof InsufficientFunds
     */
    message: string;
}


/**
 * @export
 */
export const InsufficientFundsCodeEnum = {
    InsufficientFunds: 'INSUFFICIENT_FUNDS'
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
     * @type {string}
     * @memberof Mandate
     */
    id: string;
    /**
     *
     * @type {number}
     * @memberof Mandate
     */
    fromAccountId: number;
    /**
     *
     * @type {Array<number>}
     * @memberof Mandate
     */
    payeeAccountIds: Array<number>;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    currency: string;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    maxAmountPerPayment: string;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    maxTotalAmount: string;
    /**
     *
     * @type {number}
     * @memberof Mandate
     */
    maxUses: number;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    stepUpThreshold?: string | null;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    validUntil: string;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    purpose: string;
    /**
     * An ACTIVE mandate past validUntil is reported as EXPIRED.
     * @type {string}
     * @memberof Mandate
     */
    status: MandateStatusEnum;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    usedAmount: string;
    /**
     *
     * @type {number}
     * @memberof Mandate
     */
    usedCount: number;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    remainingAmount: string;
    /**
     *
     * @type {string}
     * @memberof Mandate
     */
    createdAt: string;
    /**
     *
     * @type {string}
     * @memberof Mandate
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
    Expired: 'EXPIRED'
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
     * @type {string}
     * @memberof MandateConfirmation
     */
    confirmationToken: string;
    /**
     * Five minutes after issue.
     * @type {string}
     * @memberof MandateConfirmation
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
     * @type {number}
     * @memberof MandateConfirmationRequest
     */
    toAccountId: number;
    /**
     *
     * @type {string}
     * @memberof MandateConfirmationRequest
     */
    amount: string;
    /**
     *
     * @type {string}
     * @memberof MandateConfirmationRequest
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
     * @type {number}
     * @memberof MandateCreateRequest
     */
    fromAccountId: number;
    /**
     *
     * @type {Array<number>}
     * @memberof MandateCreateRequest
     */
    payeeAccountIds: Array<number>;
    /**
     * ISO 4217. Must be the currency of fromAccountId.
     * @type {string}
     * @memberof MandateCreateRequest
     */
    currency: string;
    /**
     * Decimal string, greater than 0, at most 4 decimals.
     * @type {string}
     * @memberof MandateCreateRequest
     */
    maxAmountPerPayment: string;
    /**
     * Decimal string, at least maxAmountPerPayment.
     * @type {string}
     * @memberof MandateCreateRequest
     */
    maxTotalAmount: string;
    /**
     *
     * @type {number}
     * @memberof MandateCreateRequest
     */
    maxUses: number;
    /**
     * Decimal string, at least 0. Payments above it need customer confirmation. Null means never.
     * @type {string}
     * @memberof MandateCreateRequest
     */
    stepUpThreshold?: string | null;
    /**
     * In the future and at most 366 days ahead.
     * @type {string}
     * @memberof MandateCreateRequest
     */
    validUntil: string;
    /**
     *
     * @type {string}
     * @memberof MandateCreateRequest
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
     * @type {number}
     * @memberof MandatePayment
     */
    transactionId: number;
    /**
     *
     * @type {number}
     * @memberof MandatePayment
     */
    toAccountId: number;
    /**
     *
     * @type {string}
     * @memberof MandatePayment
     */
    amount: string;
    /**
     *
     * @type {string}
     * @memberof MandatePayment
     */
    agentRunId: string;
    /**
     *
     * @type {string}
     * @memberof MandatePayment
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
     * @type {string}
     * @memberof MovementError
     */
    code: string;
    /**
     *
     * @type {string}
     * @memberof MovementError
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
     * @type {string}
     * @memberof MovementIntent
     */
    type: MovementIntentTypeEnum;
    /**
     *
     * @type {number}
     * @memberof MovementIntent
     */
    fromAccountId?: number;
    /**
     *
     * @type {number}
     * @memberof MovementIntent
     */
    toAccountId?: number;
    /**
     *
     * @type {MovementMoney}
     * @memberof MovementIntent
     */
    money: MovementMoney;
    /**
     *
     * @type {string}
     * @memberof MovementIntent
     */
    description?: string;
}


/**
 * @export
 */
export const MovementIntentTypeEnum = {
    Deposit: 'DEPOSIT',
    Withdrawal: 'WITHDRAWAL',
    Transfer: 'TRANSFER'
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
     * @type {string}
     * @memberof MovementMoney
     */
    currency: string;
    /**
     * Positive exact amount within the supported currency scale. Excess precision is rejected.
     * @type {string}
     * @memberof MovementMoney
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
     * @type {string}
     * @memberof MovementOutcome
     */
    id: string;
    /**
     * POSTED requires durable account posting. REJECTED requires confirmation that no posting occurred and any hold was released.
     *
     * @type {string}
     * @memberof MovementOutcome
     */
    status: MovementOutcomeStatusEnum;
    /**
     * Machine-readable reason for a pending or rejected outcome. Pending: SCREENING_UNAVAILABLE, LEDGER_UNRESOLVED, LIMIT_BUSY (the customer's limit check will be retried shortly). Rejected: FRAUD_REJECTED, ACCOUNT_NOT_FOUND, ACCOUNT_INACTIVE, CURRENCY_MISMATCH, INSUFFICIENT_AVAILABLE_FUNDS, CREDIT_CARD_PURCHASES_ONLY, LIMIT_EXCEEDED_PER_TRANSACTION, LIMIT_EXCEEDED_DAILY, LIMIT_EXCEEDED_VELOCITY and LIMIT_CURRENCY_UNSUPPORTED.
     *
     * @type {string}
     * @memberof MovementOutcome
     */
    reasonCode?: string;
    /**
     *
     * @type {string}
     * @memberof MovementOutcome
     */
    createdAt: string;
    /**
     *
     * @type {string}
     * @memberof MovementOutcome
     */
    updatedAt: string;
}


/**
 * @export
 */
export const MovementOutcomeStatusEnum = {
    Pending: 'PENDING',
    Posted: 'POSTED',
    Rejected: 'REJECTED'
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
     * @type {string}
     * @memberof Payee
     */
    id: string;
    /**
     *
     * @type {PaymentRail}
     * @memberof Payee
     */
    rail: PaymentRail;
    /**
     *
     * @type {string}
     * @memberof Payee
     */
    name: string;
    /**
     * Display text of where the money goes.
     * @type {string}
     * @memberof Payee
     */
    destination: string;
    /**
     *
     * @type {string}
     * @memberof Payee
     */
    bsb?: string | null;
    /**
     *
     * @type {string}
     * @memberof Payee
     */
    accountNumber?: string | null;
    /**
     * Lower-case email, +614 mobile or 11-digit ABN.
     * @type {string}
     * @memberof Payee
     */
    payId?: string | null;
    /**
     *
     * @type {string}
     * @memberof Payee
     */
    billerCode?: string | null;
    /**
     *
     * @type {string}
     * @memberof Payee
     */
    crn?: string | null;
    /**
     *
     * @type {string}
     * @memberof Payee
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
     * @type {PaymentRail}
     * @memberof PayeeCreateRequest
     */
    rail: PaymentRail;
    /**
     *
     * @type {string}
     * @memberof PayeeCreateRequest
     */
    name?: string;
    /**
     *
     * @type {string}
     * @memberof PayeeCreateRequest
     */
    bsb?: string;
    /**
     *
     * @type {string}
     * @memberof PayeeCreateRequest
     */
    accountNumber?: string;
    /**
     *
     * @type {string}
     * @memberof PayeeCreateRequest
     */
    payId?: string;
    /**
     *
     * @type {string}
     * @memberof PayeeCreateRequest
     */
    billerCode?: string;
    /**
     * BPAY customer reference number, ending in a Mod 10 check digit.
     * @type {string}
     * @memberof PayeeCreateRequest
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
     * @type {string}
     * @memberof PayeeNameCheck
     */
    result: PayeeNameCheckResultEnum;
    /**
     * The name on the account, for CLOSE_MATCH only.
     * @type {string}
     * @memberof PayeeNameCheck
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
    Unavailable: 'UNAVAILABLE'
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
     * @type {string}
     * @memberof PayeeNameCheckRequest
     */
    name: string;
    /**
     *
     * @type {string}
     * @memberof PayeeNameCheckRequest
     */
    bsb: string;
    /**
     *
     * @type {string}
     * @memberof PayeeNameCheckRequest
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
     * @type {number}
     * @memberof PayeePaymentRequest
     */
    fromAccountId: number;
    /**
     *
     * @type {string}
     * @memberof PayeePaymentRequest
     */
    payeeId: string;
    /**
     * Australian dollars, at most two decimals.
     * @type {string}
     * @memberof PayeePaymentRequest
     */
    amount: string;
    /**
     * Message to the payee. At most 18 characters for ACCOUNT and 280 for PAYID; not allowed for BPAY.
     * @type {string}
     * @memberof PayeePaymentRequest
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
    Quarterly: 'QUARTERLY'
} as const;
export type PaymentFrequency = typeof PaymentFrequency[keyof typeof PaymentFrequency];


/**
 * How the payee is addressed. ACCOUNT is BSB and account number.
 * @export
 */
export const PaymentRail = {
    Account: 'ACCOUNT',
    Payid: 'PAYID',
    Bpay: 'BPAY'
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
     * @type {string}
     * @memberof Problem
     */
    type?: string;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    title?: string;
    /**
     *
     * @type {number}
     * @memberof Problem
     */
    status?: number;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    detail?: string;
    /**
     * Stable machine-readable error code.
     * @type {string}
     * @memberof Problem
     */
    code: string;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    limit?: ProblemLimitEnum;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    limitValue?: string;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    used?: string;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    requested?: string;
    /**
     *
     * @type {string}
     * @memberof Problem
     */
    currency?: string;
}


/**
 * @export
 */
export const ProblemLimitEnum = {
    PerTransaction: 'PER_TRANSACTION',
    Daily: 'DAILY',
    Velocity: 'VELOCITY'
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
     * @type {string}
     * @memberof ScheduledPayment
     */
    id: string;
    /**
     *
     * @type {number}
     * @memberof ScheduledPayment
     */
    fromAccountId: number;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    payeeId: string;
    /**
     *
     * @type {PaymentRail}
     * @memberof ScheduledPayment
     */
    rail: PaymentRail;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    payeeName: string;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    payeeDestination: string;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    amount: string;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    reference?: string | null;
    /**
     *
     * @type {PaymentFrequency}
     * @memberof ScheduledPayment
     */
    frequency: PaymentFrequency;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    startDate: string;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    endDate?: string | null;
    /**
     * Null once finished or cancelled.
     * @type {string}
     * @memberof ScheduledPayment
     */
    nextDate?: string | null;
    /**
     *
     * @type {string}
     * @memberof ScheduledPayment
     */
    status: ScheduledPaymentStatusEnum;
    /**
     *
     * @type {ScheduledPaymentRun}
     * @memberof ScheduledPayment
     */
    lastRun?: ScheduledPaymentRun;
}


/**
 * @export
 */
export const ScheduledPaymentStatusEnum = {
    Active: 'ACTIVE',
    Finished: 'FINISHED',
    Cancelled: 'CANCELLED'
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
     * @type {number}
     * @memberof ScheduledPaymentRequest
     */
    fromAccountId: number;
    /**
     *
     * @type {string}
     * @memberof ScheduledPaymentRequest
     */
    payeeId: string;
    /**
     * Australian dollars, at most two decimals.
     * @type {string}
     * @memberof ScheduledPaymentRequest
     */
    amount: string;
    /**
     * As in PayeePaymentRequest.
     * @type {string}
     * @memberof ScheduledPaymentRequest
     */
    reference?: string;
    /**
     *
     * @type {PaymentFrequency}
     * @memberof ScheduledPaymentRequest
     */
    frequency: PaymentFrequency;
    /**
     * First payment, from today to a year from now.
     * @type {string}
     * @memberof ScheduledPaymentRequest
     */
    startDate: string;
    /**
     * No payment is made after this date. Not allowed for ONCE.
     * @type {string}
     * @memberof ScheduledPaymentRequest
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
     * @type {string}
     * @memberof ScheduledPaymentRun
     */
    date: string;
    /**
     *
     * @type {string}
     * @memberof ScheduledPaymentRun
     */
    outcome: ScheduledPaymentRunOutcomeEnum;
    /**
     *
     * @type {number}
     * @memberof ScheduledPaymentRun
     */
    transactionId?: number | null;
    /**
     *
     * @type {string}
     * @memberof ScheduledPaymentRun
     */
    failureCode?: string | null;
    /**
     * Why the payment was refused, worded for the customer.
     * @type {string}
     * @memberof ScheduledPaymentRun
     */
    failureDetail?: string | null;
}


/**
 * @export
 */
export const ScheduledPaymentRunOutcomeEnum = {
    Paid: 'PAID',
    UnderReview: 'UNDER_REVIEW',
    Failed: 'FAILED'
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
     * @type {TransactionCategory}
     * @memberof SpendingBucket
     */
    category: TransactionCategory;
    /**
     * ISO 4217. Rows with no recorded currency use the limit currency.
     * @type {string}
     * @memberof SpendingBucket
     */
    currency: string;
    /**
     *
     * @type {number}
     * @memberof SpendingBucket
     */
    count: number;
    /**
     * Decimal string at scale 2. Not summed across currencies.
     * @type {string}
     * @memberof SpendingBucket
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
    Other: 'OTHER'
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
     * @type {TransactionCategory}
     * @memberof TransactionCategoryUpdate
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
     * @type {Array<TransactionResponse>}
     * @memberof TransactionPage
     */
    content: Array<TransactionResponse>;
    /**
     *
     * @type {object}
     * @memberof TransactionPage
     */
    pageable: object;
    /**
     *
     * @type {object}
     * @memberof TransactionPage
     */
    sort: object;
    /**
     *
     * @type {boolean}
     * @memberof TransactionPage
     */
    last: boolean;
    /**
     *
     * @type {boolean}
     * @memberof TransactionPage
     */
    first: boolean;
    /**
     *
     * @type {boolean}
     * @memberof TransactionPage
     */
    empty: boolean;
    /**
     *
     * @type {number}
     * @memberof TransactionPage
     */
    totalPages: number;
    /**
     *
     * @type {number}
     * @memberof TransactionPage
     */
    totalElements: number;
    /**
     *
     * @type {number}
     * @memberof TransactionPage
     */
    size: number;
    /**
     *
     * @type {number}
     * @memberof TransactionPage
     */
    number: number;
    /**
     *
     * @type {number}
     * @memberof TransactionPage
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
     * @type {number}
     * @memberof TransactionResponse
     */
    id?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionResponse
     */
    userId?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionResponse
     */
    fromAccountId?: number | null;
    /**
     *
     * @type {number}
     * @memberof TransactionResponse
     */
    toAccountId?: number | null;
    /**
     *
     * @type {number}
     * @memberof TransactionResponse
     */
    amount?: number;
    /**
     * ISO 4217 currency of amount. Null when the transaction was stored before the currency was recorded.
     * @type {string}
     * @memberof TransactionResponse
     */
    currency?: string | null;
    /**
     *
     * @type {string}
     * @memberof TransactionResponse
     */
    type?: string;
    /**
     * PENDING, COMPLETED, FAILED, CANCELLED or HELD. HELD means a large transfer or withdrawal is waiting for an operator; no money has moved.
     *
     * @type {string}
     * @memberof TransactionResponse
     */
    status?: string;
    /**
     * When the transaction was requested, as a UTC date and time with no zone suffix.
     * @type {string}
     * @memberof TransactionResponse
     */
    createdAt?: string;
    /**
     *
     * @type {string}
     * @memberof TransactionResponse
     */
    processedAt?: string;
    /**
     *
     * @type {string}
     * @memberof TransactionResponse
     */
    timestamp?: string;
    /**
     * Cross-currency transfers only. The quote the transfer consumed.
     * @type {string}
     * @memberof TransactionResponse
     */
    fxQuoteId?: string | null;
    /**
     * Cross-currency transfers only. The applied customer rate (target per one unit of source).
     * @type {string}
     * @memberof TransactionResponse
     */
    fxRate?: string | null;
    /**
     * Cross-currency transfers only. Currency of amount, the debit leg.
     * @type {string}
     * @memberof TransactionResponse
     */
    fxSourceCurrency?: string | null;
    /**
     * Cross-currency transfers only. Currency of the destination account.
     * @type {string}
     * @memberof TransactionResponse
     */
    fxTargetCurrency?: string | null;
    /**
     * Cross-currency transfers only. Exact decimal credited to the destination account in fxTargetCurrency.
     * @type {string}
     * @memberof TransactionResponse
     */
    fxConvertedAmount?: string | null;
    /**
     *
     * @type {string}
     * @memberof TransactionResponse
     */
    description?: string | null;
    /**
     * Spending category. Defaults from the merchant category code, or from the transaction type when no code was sent.
     * @type {string}
     * @memberof TransactionResponse
     */
    category?: TransactionResponseCategoryEnum;
    /**
     * ISO 18245 code the caller sent. Absent when the server used its fraud default and did not store that default.
     * @type {string}
     * @memberof TransactionResponse
     */
    merchantCategoryCode?: string | null;
    /**
     *
     * @type {string}
     * @memberof TransactionResponse
     */
    counterpartyName?: string | null;
    /**
     * CUSTOMER after a recategorisation or when the create request named a category.
     * @type {string}
     * @memberof TransactionResponse
     */
    categorySource?: TransactionResponseCategorySourceEnum;
    /**
     * ACCOUNT, PAYID or BPAY for a payment to a saved payee, otherwise null.
     * @type {string}
     * @memberof TransactionResponse
     */
    paymentRail?: string | null;
    /**
     * Where a payment to a saved payee went, as it was when the payment was made.
     * @type {string}
     * @memberof TransactionResponse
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
    Other: 'OTHER'
} as const;
export type TransactionResponseCategoryEnum = typeof TransactionResponseCategoryEnum[keyof typeof TransactionResponseCategoryEnum];

/**
 * @export
 */
export const TransactionResponseCategorySourceEnum = {
    System: 'SYSTEM',
    Customer: 'CUSTOMER'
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
     * @type {number}
     * @memberof TransactionSummary
     */
    totalTransactions?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionSummary
     */
    totalDeposits?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionSummary
     */
    totalWithdrawals?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionSummary
     */
    totalTransfers?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionSummary
     */
    pendingTransactions?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionSummary
     */
    completedTransactions?: number;
    /**
     *
     * @type {number}
     * @memberof TransactionSummary
     */
    failedTransactions?: number;
    /**
     *
     * @type {{ [key: string]: number; }}
     * @memberof TransactionSummary
     */
    transactionsByType?: { [key: string]: number; };
    /**
     *
     * @type {{ [key: string]: number; }}
     * @memberof TransactionSummary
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
     * @type {number}
     * @memberof TransferRequest
     */
    fromAccountId: number;
    /**
     *
     * @type {number}
     * @memberof TransferRequest
     */
    toAccountId: number;
    /**
     *
     * @type {number}
     * @memberof TransferRequest
     */
    amount: number;
    /**
     *
     * @type {string}
     * @memberof TransferRequest
     */
    description?: string;
    /**
     * FX rate lock for a transfer between accounts in different currencies. Required for those; a cross-currency transfer without it is refused with CROSS_CURRENCY_UNSUPPORTED. The quote must be the caller's own, unexpired and unused (FX_QUOTE_NOT_FOUND, FX_QUOTE_EXPIRED, FX_QUOTE_ALREADY_USED) and match the accounts' currencies (FX_QUOTE_CURRENCY_MISMATCH). It is consumed atomically with the movement, or when the transfer is held for review, and single use. The destination is credited the quoted converted amount in its own currency.
     *
     * @type {string}
     * @memberof TransferRequest
     */
    quoteId?: string;
    /**
     * ISO 18245 merchant category. When set, fraud is screened with this code and it is stored.
     * @type {string}
     * @memberof TransferRequest
     */
    merchantCategoryCode?: string;
    /**
     *
     * @type {TransactionCategory}
     * @memberof TransferRequest
     */
    category?: TransactionCategory;
    /**
     *
     * @type {string}
     * @memberof TransferRequest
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
     * @type {number}
     * @memberof WithdrawRequest
     */
    accountId: number;
    /**
     *
     * @type {number}
     * @memberof WithdrawRequest
     */
    amount: number;
    /**
     *
     * @type {string}
     * @memberof WithdrawRequest
     */
    description?: string;
    /**
     * ISO 18245 merchant category. When set, fraud is screened with this code and it is stored.
     * @type {string}
     * @memberof WithdrawRequest
     */
    merchantCategoryCode?: string;
    /**
     *
     * @type {TransactionCategory}
     * @memberof WithdrawRequest
     */
    category?: TransactionCategory;
    /**
     *
     * @type {string}
     * @memberof WithdrawRequest
     */
    counterpartyName?: string;
}
