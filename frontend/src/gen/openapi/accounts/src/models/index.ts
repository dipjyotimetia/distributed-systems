/* tslint:disable */
/* eslint-disable */
/**
 *
 * @export
 * @interface AccountCreateRequest
 */
export interface AccountCreateRequest {
    /**
     *
     * @type {string}
     * @memberof AccountCreateRequest
     */
    accountType: AccountCreateRequestAccountTypeEnum;
    /**
     *
     * @type {number}
     * @memberof AccountCreateRequest
     */
    initialBalance?: number;
    /**
     * ISO 4217 code. Omitted means AUD.
     * @type {string}
     * @memberof AccountCreateRequest
     */
    currency?: string;
    /**
     * Customer label, 1-40 characters. It must start with a letter or number and may contain letters, numbers, spaces, periods, apostrophes and hyphens. Omitted leaves the account unnamed.
     *
     * @type {string}
     * @memberof AccountCreateRequest
     */
    nickname?: string;
}


/**
 * @export
 */
export const AccountCreateRequestAccountTypeEnum = {
    Checking: 'CHECKING',
    Savings: 'SAVINGS',
    Credit: 'CREDIT',
    Investment: 'INVESTMENT'
} as const;
export type AccountCreateRequestAccountTypeEnum = typeof AccountCreateRequestAccountTypeEnum[keyof typeof AccountCreateRequestAccountTypeEnum];

/**
 * @type AccountListOrPage
 * Account array, or an account page when page or size is supplied
 * @export
 */
export type AccountListOrPage = AccountPage | Array<AccountResponse>;
/**
 *
 * @export
 * @interface AccountNickname
 */
export interface AccountNickname {
    /**
     * Replacement label, or null to clear it.
     * @type {string}
     * @memberof AccountNickname
     */
    nickname: string | null;
}
/**
 *
 * @export
 * @interface AccountPage
 */
export interface AccountPage {
    /**
     *
     * @type {Array<AccountResponse>}
     * @memberof AccountPage
     */
    content: Array<AccountResponse>;
    /**
     *
     * @type {object}
     * @memberof AccountPage
     */
    pageable: object;
    /**
     *
     * @type {object}
     * @memberof AccountPage
     */
    sort: object;
    /**
     *
     * @type {boolean}
     * @memberof AccountPage
     */
    last: boolean;
    /**
     *
     * @type {boolean}
     * @memberof AccountPage
     */
    first: boolean;
    /**
     *
     * @type {boolean}
     * @memberof AccountPage
     */
    empty: boolean;
    /**
     *
     * @type {number}
     * @memberof AccountPage
     */
    totalPages: number;
    /**
     *
     * @type {number}
     * @memberof AccountPage
     */
    totalElements: number;
    /**
     *
     * @type {number}
     * @memberof AccountPage
     */
    size: number;
    /**
     *
     * @type {number}
     * @memberof AccountPage
     */
    number: number;
    /**
     *
     * @type {number}
     * @memberof AccountPage
     */
    numberOfElements: number;
}
/**
 *
 * @export
 * @interface AccountProduct
 */
export interface AccountProduct {
    /**
     *
     * @type {string}
     * @memberof AccountProduct
     */
    code: AccountProductCodeEnum;
    /**
     *
     * @type {string}
     * @memberof AccountProduct
     */
    name: string;
    /**
     *
     * @type {string}
     * @memberof AccountProduct
     */
    summary: string;
    /**
     * Decimal fraction from ledger.eod.interest-rates. 0.0250 is 2.5% a year. Unlisted types are 0.
     * @type {string}
     * @memberof AccountProduct
     */
    annualInterestRate: string;
    /**
     * Decimal from ledger.eod.monthly-fees, charged on the last business day in the account currency. A shortfall is waived into fee arrears and is not collected later. Unlisted types are 0.
     *
     * @type {string}
     * @memberof AccountProduct
     */
    monthlyFee: string;
    /**
     * MONTH_END when the rate is positive. Posted down to the currency minor unit; the residue is carried.
     * @type {string}
     * @memberof AccountProduct
     */
    interestPosting: AccountProductInterestPostingEnum;
    /**
     *
     * @type {string}
     * @memberof AccountProduct
     */
    feePosting: AccountProductFeePostingEnum;
    /**
     * ACT/365 Fixed (actual days over a 365-day year, including leap years) when the rate is positive.
     * @type {string}
     * @memberof AccountProduct
     */
    accrualBasis: AccountProductAccrualBasisEnum;
}


/**
 * @export
 */
export const AccountProductCodeEnum = {
    Checking: 'CHECKING',
    Savings: 'SAVINGS',
    Credit: 'CREDIT',
    Investment: 'INVESTMENT'
} as const;
export type AccountProductCodeEnum = typeof AccountProductCodeEnum[keyof typeof AccountProductCodeEnum];

/**
 * @export
 */
export const AccountProductInterestPostingEnum = {
    None: 'NONE',
    MonthEnd: 'MONTH_END'
} as const;
export type AccountProductInterestPostingEnum = typeof AccountProductInterestPostingEnum[keyof typeof AccountProductInterestPostingEnum];

/**
 * @export
 */
export const AccountProductFeePostingEnum = {
    None: 'NONE',
    MonthEnd: 'MONTH_END'
} as const;
export type AccountProductFeePostingEnum = typeof AccountProductFeePostingEnum[keyof typeof AccountProductFeePostingEnum];

/**
 * @export
 */
export const AccountProductAccrualBasisEnum = {
    None: 'NONE',
    Act365F: 'ACT_365F'
} as const;
export type AccountProductAccrualBasisEnum = typeof AccountProductAccrualBasisEnum[keyof typeof AccountProductAccrualBasisEnum];

/**
 *
 * @export
 * @interface AccountResponse
 */
export interface AccountResponse {
    /**
     *
     * @type {number}
     * @memberof AccountResponse
     */
    id?: number;
    /**
     *
     * @type {number}
     * @memberof AccountResponse
     */
    userId?: number;
    /**
     * Bank State Branch, six digits without a hyphen. The same for every account at this bank.
     * @type {string}
     * @memberof AccountResponse
     */
    bsb?: string;
    /**
     * Nine digits. Accounts opened before BSBs were introduced keep their 12-digit number.
     * @type {string}
     * @memberof AccountResponse
     */
    accountNumber?: string;
    /**
     * Posted ledger balance. Negative on a credit card while money is owed.
     * @type {number}
     * @memberof AccountResponse
     */
    balance?: number;
    /**
     * How far below zero the balance may go. Null unless the account is a credit card.
     * @type {number}
     * @memberof AccountResponse
     */
    creditLimit?: number | null;
    /**
     * Sum of RESERVED movement reservations that debit this account.
     * @type {number}
     * @memberof AccountResponse
     */
    heldAmount?: number;
    /**
     * Posted balance minus heldAmount, plus creditLimit on a credit card. This is what the customer can still spend.
     * @type {number}
     * @memberof AccountResponse
     */
    availableBalance?: number;
    /**
     *
     * @type {string}
     * @memberof AccountResponse
     */
    accountType?: string;
    /**
     *
     * @type {string}
     * @memberof AccountResponse
     */
    currency?: string;
    /**
     *
     * @type {AccountStatus}
     * @memberof AccountResponse
     */
    status?: AccountStatus;
    /**
     * Customer label. Null when the account has none.
     * @type {string}
     * @memberof AccountResponse
     */
    nickname?: string | null;
    /**
     *
     * @type {string}
     * @memberof AccountResponse
     */
    createdAt?: string;
    /**
     *
     * @type {string}
     * @memberof AccountResponse
     */
    updatedAt?: string;
}



/**
 *
 * @export
 */
export const AccountStatus = {
    Active: 'ACTIVE',
    Inactive: 'INACTIVE',
    Frozen: 'FROZEN',
    Closed: 'CLOSED'
} as const;
export type AccountStatus = typeof AccountStatus[keyof typeof AccountStatus];

/**
 *
 * @export
 * @interface AccountSummary
 */
export interface AccountSummary {
    /**
     *
     * @type {number}
     * @memberof AccountSummary
     */
    totalAccounts?: number;
    /**
     *
     * @type {number}
     * @memberof AccountSummary
     */
    activeAccounts?: number;
    /**
     *
     * @type {number}
     * @memberof AccountSummary
     */
    totalBalance?: number;
    /**
     *
     * @type {{ [key: string]: number; }}
     * @memberof AccountSummary
     */
    accountsByType?: { [key: string]: number; };
}
/**
 *
 * @export
 * @interface AccountUpdateRequest
 */
export interface AccountUpdateRequest {
    /**
     *
     * @type {string}
     * @memberof AccountUpdateRequest
     */
    accountType?: AccountUpdateRequestAccountTypeEnum;
    /**
     *
     * @type {string}
     * @memberof AccountUpdateRequest
     */
    status?: AccountUpdateRequestStatusEnum;
}


/**
 * @export
 */
export const AccountUpdateRequestAccountTypeEnum = {
    Checking: 'CHECKING',
    Savings: 'SAVINGS',
    Credit: 'CREDIT',
    Investment: 'INVESTMENT'
} as const;
export type AccountUpdateRequestAccountTypeEnum = typeof AccountUpdateRequestAccountTypeEnum[keyof typeof AccountUpdateRequestAccountTypeEnum];

/**
 * @export
 */
export const AccountUpdateRequestStatusEnum = {
    Active: 'ACTIVE',
    Frozen: 'FROZEN',
    Closed: 'CLOSED'
} as const;
export type AccountUpdateRequestStatusEnum = typeof AccountUpdateRequestStatusEnum[keyof typeof AccountUpdateRequestStatusEnum];

/**
 *
 * @export
 * @interface BalanceResponse
 */
export interface BalanceResponse {
    /**
     *
     * @type {number}
     * @memberof BalanceResponse
     */
    accountId?: number;
    /**
     *
     * @type {string}
     * @memberof BalanceResponse
     */
    currency?: string;
    /**
     * Posted ledger balance.
     * @type {number}
     * @memberof BalanceResponse
     */
    balance?: number;
    /**
     * Sum of RESERVED movement reservations that debit this account.
     * @type {number}
     * @memberof BalanceResponse
     */
    heldAmount?: number;
    /**
     * Posted balance minus heldAmount.
     * @type {number}
     * @memberof BalanceResponse
     */
    availableBalance?: number;
    /**
     *
     * @type {string}
     * @memberof BalanceResponse
     */
    accountNumber?: string;
}
/**
 *
 * @export
 * @interface BalanceUpdateRequest
 */
export interface BalanceUpdateRequest {
    /**
     *
     * @type {number}
     * @memberof BalanceUpdateRequest
     */
    balance: number;
}
/**
 *
 * @export
 * @interface CreditCard
 */
export interface CreditCard {
    /**
     *
     * @type {number}
     * @memberof CreditCard
     */
    accountId: number;
    /**
     * As a fraction. 0.1999 is 19.99% a year.
     * @type {number}
     * @memberof CreditCard
     */
    annualRate: number;
    /**
     *
     * @type {number}
     * @memberof CreditCard
     */
    creditLimit: number;
    /**
     *
     * @type {number}
     * @memberof CreditCard
     */
    owing: number;
    /**
     *
     * @type {number}
     * @memberof CreditCard
     */
    available: number;
    /**
     *
     * @type {number}
     * @memberof CreditCard
     */
    lateFee: number;
    /**
     * True while the last due statement was not paid in full.
     * @type {boolean}
     * @memberof CreditCard
     */
    chargingInterest: boolean;
    /**
     * Interest accrued this month and not charged yet.
     * @type {number}
     * @memberof CreditCard
     */
    interestToDate: number;
    /**
     *
     * @type {CreditCardStatement}
     * @memberof CreditCard
     */
    statement?: CreditCardStatement;
    /**
     * The latest 50 postings, newest first.
     * @type {Array<CreditCardActivity>}
     * @memberof CreditCard
     */
    activity: Array<CreditCardActivity>;
}
/**
 *
 * @export
 * @interface CreditCardActivity
 */
export interface CreditCardActivity {
    /**
     *
     * @type {number}
     * @memberof CreditCardActivity
     */
    id: number;
    /**
     *
     * @type {string}
     * @memberof CreditCardActivity
     */
    postedAt: string;
    /**
     * Negative for spending, interest and fees. Positive for repayments and refunds.
     * @type {number}
     * @memberof CreditCardActivity
     */
    amount: number;
    /**
     * What posted it, for example MOVEMENT, CARD_INTEREST or CARD_LATE_FEE.
     * @type {string}
     * @memberof CreditCardActivity
     */
    source: string;
    /**
     * Statement text. For a purchase, the merchant.
     * @type {string}
     * @memberof CreditCardActivity
     */
    description?: string | null;
}
/**
 *
 * @export
 * @interface CreditCardApplication
 */
export interface CreditCardApplication {
    /**
     * A whole hundred within the offered range (1000 to 20000 by default).
     * @type {number}
     * @memberof CreditCardApplication
     */
    requestedLimit: number;
    /**
     * After tax.
     * @type {number}
     * @memberof CreditCardApplication
     */
    monthlyIncome: number;
    /**
     * Living costs, rent or home loan, and other debts.
     * @type {number}
     * @memberof CreditCardApplication
     */
    monthlyExpenses: number;
}
/**
 *
 * @export
 * @interface CreditCardDecision
 */
export interface CreditCardDecision {
    /**
     *
     * @type {boolean}
     * @memberof CreditCardDecision
     */
    approved: boolean;
    /**
     * The largest limit this income and these expenses support. Below 1000 no card is offered.
     * @type {number}
     * @memberof CreditCardDecision
     */
    maximumLimit: number;
    /**
     *
     * @type {AccountResponse}
     * @memberof CreditCardDecision
     */
    account?: AccountResponse;
}
/**
 * The latest month-end statement. Absent until the first one.
 * @export
 * @interface CreditCardStatement
 */
export interface CreditCardStatement {
    /**
     *
     * @type {string}
     * @memberof CreditCardStatement
     */
    statementDate: string;
    /**
     *
     * @type {string}
     * @memberof CreditCardStatement
     */
    dueDate: string;
    /**
     *
     * @type {number}
     * @memberof CreditCardStatement
     */
    closingBalance: number;
    /**
     *
     * @type {number}
     * @memberof CreditCardStatement
     */
    minimumDue: number;
    /**
     * Received since the statement date, refunds included.
     * @type {number}
     * @memberof CreditCardStatement
     */
    paid: number;
    /**
     * Still to pay to clear the statement and avoid interest.
     * @type {number}
     * @memberof CreditCardStatement
     */
    remaining: number;
    /**
     * Still to pay to avoid a late fee.
     * @type {number}
     * @memberof CreditCardStatement
     */
    minimumRemaining: number;
    /**
     * Null until the due date has passed.
     * @type {string}
     * @memberof CreditCardStatement
     */
    outcome?: CreditCardStatementOutcomeEnum | null;
}


/**
 * @export
 */
export const CreditCardStatementOutcomeEnum = {
    NothingDue: 'NOTHING_DUE',
    Paid: 'PAID',
    Minimum: 'MINIMUM',
    Missed: 'MISSED'
} as const;
export type CreditCardStatementOutcomeEnum = typeof CreditCardStatementOutcomeEnum[keyof typeof CreditCardStatementOutcomeEnum];

/**
 *
 * @export
 * @interface EodRun
 */
export interface EodRun {
    /**
     *
     * @type {string}
     * @memberof EodRun
     */
    businessDate: string;
    /**
     *
     * @type {string}
     * @memberof EodRun
     */
    status: EodRunStatusEnum;
    /**
     *
     * @type {number}
     * @memberof EodRun
     */
    accountsProcessed: number;
    /**
     * Accounts recorded in eod_exceptions for this date
     * @type {number}
     * @memberof EodRun
     */
    exceptions: number;
    /**
     *
     * @type {string}
     * @memberof EodRun
     */
    startedAt?: string;
    /**
     *
     * @type {string}
     * @memberof EodRun
     */
    completedAt?: string;
    /**
     *
     * @type {string}
     * @memberof EodRun
     */
    error?: string;
    /**
     * True when the date was already closed and nothing ran
     * @type {boolean}
     * @memberof EodRun
     */
    alreadyCompleted: boolean;
}


/**
 * @export
 */
export const EodRunStatusEnum = {
    Running: 'RUNNING',
    Completed: 'COMPLETED',
    CompletedWithExceptions: 'COMPLETED_WITH_EXCEPTIONS',
    Failed: 'FAILED'
} as const;
export type EodRunStatusEnum = typeof EodRunStatusEnum[keyof typeof EodRunStatusEnum];

/**
 *
 * @export
 * @interface ExactBalances
 */
export interface ExactBalances {
    /**
     *
     * @type {string}
     * @memberof ExactBalances
     */
    currency: string;
    /**
     *
     * @type {string}
     * @memberof ExactBalances
     */
    postedBalance: string;
    /**
     *
     * @type {string}
     * @memberof ExactBalances
     */
    heldAmount: string;
    /**
     *
     * @type {string}
     * @memberof ExactBalances
     */
    availableBalance: string;
    /**
     *
     * @type {string}
     * @memberof ExactBalances
     */
    asOf: string;
    /**
     *
     * @type {string}
     * @memberof ExactBalances
     */
    postingCoverageStart?: string;
}
/**
 *
 * @export
 * @interface LedgerDrift
 */
export interface LedgerDrift {
    /**
     *
     * @type {number}
     * @memberof LedgerDrift
     */
    accountId: number;
    /**
     *
     * @type {string}
     * @memberof LedgerDrift
     */
    currency: string;
    /**
     * Stored account balance (decimal string)
     * @type {string}
     * @memberof LedgerDrift
     */
    balance: string;
    /**
     * Balance derived from journal lines (decimal string)
     * @type {string}
     * @memberof LedgerDrift
     */
    journalBalance: string;
}
/**
 *
 * @export
 * @interface LedgerProblem
 */
export interface LedgerProblem {
    [key: string]: any | any;
    /**
     *
     * @type {string}
     * @memberof LedgerProblem
     */
    type?: string;
    /**
     *
     * @type {string}
     * @memberof LedgerProblem
     */
    title?: string;
    /**
     *
     * @type {number}
     * @memberof LedgerProblem
     */
    status?: number;
    /**
     *
     * @type {string}
     * @memberof LedgerProblem
     */
    detail?: string;
    /**
     *
     * @type {string}
     * @memberof LedgerProblem
     */
    instance?: string;
}
/**
 *
 * @export
 * @interface LedgerReconciliationResult
 */
export interface LedgerReconciliationResult {
    /**
     *
     * @type {string}
     * @memberof LedgerReconciliationResult
     */
    checkedAt: string;
    /**
     *
     * @type {number}
     * @memberof LedgerReconciliationResult
     */
    accountsChecked: number;
    /**
     *
     * @type {number}
     * @memberof LedgerReconciliationResult
     */
    driftCount: number;
    /**
     * Drifting accounts (may be truncated; driftCount is the full count)
     * @type {Array<LedgerDrift>}
     * @memberof LedgerReconciliationResult
     */
    drifts: Array<LedgerDrift>;
    /**
     *
     * @type {Array<TrialBalanceBreak>}
     * @memberof LedgerReconciliationResult
     */
    trialBalanceBreaks: Array<TrialBalanceBreak>;
    /**
     * driftCount is 0 and there are no trial balance breaks
     * @type {boolean}
     * @memberof LedgerReconciliationResult
     */
    consistent: boolean;
}
/**
 *
 * @export
 * @interface LedgerRepairResult
 */
export interface LedgerRepairResult {
    /**
     *
     * @type {number}
     * @memberof LedgerRepairResult
     */
    accountId: number;
    /**
     *
     * @type {string}
     * @memberof LedgerRepairResult
     */
    currency: string;
    /**
     *
     * @type {string}
     * @memberof LedgerRepairResult
     */
    balance: string;
    /**
     * Journal balance before the top-up
     * @type {string}
     * @memberof LedgerRepairResult
     */
    journalBalance: string;
    /**
     * Amount posted as GL_CONVERSION (decimal string; may be negative)
     * @type {string}
     * @memberof LedgerRepairResult
     */
    topUp: string;
}
/**
 *
 * @export
 * @interface PeriodStatement
 */
export interface PeriodStatement {
    /**
     *
     * @type {number}
     * @memberof PeriodStatement
     */
    schemaVersion: PeriodStatementSchemaVersionEnum;
    /**
     *
     * @type {number}
     * @memberof PeriodStatement
     */
    accountId: number;
    /**
     *
     * @type {StatementPeriod}
     * @memberof PeriodStatement
     */
    period: StatementPeriod;
    /**
     *
     * @type {string}
     * @memberof PeriodStatement
     */
    currency: string;
    /**
     *
     * @type {string}
     * @memberof PeriodStatement
     */
    openingBalance: string;
    /**
     *
     * @type {Array<PostedEntry>}
     * @memberof PeriodStatement
     */
    entries: Array<PostedEntry>;
    /**
     *
     * @type {string}
     * @memberof PeriodStatement
     */
    closingBalance: string;
    /**
     *
     * @type {string}
     * @memberof PeriodStatement
     */
    generatedAt: string;
}


/**
 * @export
 */
export const PeriodStatementSchemaVersionEnum = {
    NUMBER_2: 2
} as const;
export type PeriodStatementSchemaVersionEnum = typeof PeriodStatementSchemaVersionEnum[keyof typeof PeriodStatementSchemaVersionEnum];

/**
 *
 * @export
 * @interface PostedEntry
 */
export interface PostedEntry {
    /**
     *
     * @type {number}
     * @memberof PostedEntry
     */
    id: number;
    /**
     *
     * @type {string}
     * @memberof PostedEntry
     */
    operationId: string;
    /**
     *
     * @type {string}
     * @memberof PostedEntry
     */
    amount: string;
    /**
     *
     * @type {string}
     * @memberof PostedEntry
     */
    postedAt: string;
    /**
     *
     * @type {string}
     * @memberof PostedEntry
     */
    source: string;
    /**
     * Statement text, when the movement carried one.
     * @type {string}
     * @memberof PostedEntry
     */
    description?: string | null;
}
/**
 *
 * @export
 * @interface StatementExport
 */
export interface StatementExport {
    /**
     *
     * @type {string}
     * @memberof StatementExport
     */
    status?: string;
    /**
     *
     * @type {string}
     * @memberof StatementExport
     */
    key?: string;
    /**
     *
     * @type {{ [key: string]: any; }}
     * @memberof StatementExport
     */
    statement?: { [key: string]: any; };
}
/**
 *
 * @export
 * @interface StatementJob
 */
export interface StatementJob {
    /**
     *
     * @type {string}
     * @memberof StatementJob
     */
    id: string;
    /**
     *
     * @type {string}
     * @memberof StatementJob
     */
    status: string;
    /**
     *
     * @type {string}
     * @memberof StatementJob
     */
    createdAt: string;
    /**
     *
     * @type {string}
     * @memberof StatementJob
     */
    expiresAt: string;
}
/**
 *
 * @export
 * @interface StatementJobPage
 */
export interface StatementJobPage {
    /**
     *
     * @type {Array<StatementJob>}
     * @memberof StatementJobPage
     */
    items: Array<StatementJob>;
    /**
     *
     * @type {boolean}
     * @memberof StatementJobPage
     */
    hasMore: boolean;
}
/**
 *
 * @export
 * @interface StatementPeriod
 */
export interface StatementPeriod {
    /**
     * Inclusive UTC boundary
     * @type {string}
     * @memberof StatementPeriod
     */
    start: string;
    /**
     * Exclusive UTC boundary
     * @type {string}
     * @memberof StatementPeriod
     */
    end: string;
}
/**
 *
 * @export
 * @interface StatusUpdateRequest
 */
export interface StatusUpdateRequest {
    /**
     *
     * @type {string}
     * @memberof StatusUpdateRequest
     */
    status: StatusUpdateRequestStatusEnum;
}


/**
 * @export
 */
export const StatusUpdateRequestStatusEnum = {
    Active: 'ACTIVE',
    Frozen: 'FROZEN',
    Closed: 'CLOSED'
} as const;
export type StatusUpdateRequestStatusEnum = typeof StatusUpdateRequestStatusEnum[keyof typeof StatusUpdateRequestStatusEnum];

/**
 *
 * @export
 * @interface TrialBalanceBreak
 */
export interface TrialBalanceBreak {
    /**
     *
     * @type {string}
     * @memberof TrialBalanceBreak
     */
    currency: string;
    /**
     * Non-zero decimal string
     * @type {string}
     * @memberof TrialBalanceBreak
     */
    debitsMinusCredits: string;
}
