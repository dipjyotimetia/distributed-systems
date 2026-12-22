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
     */
    accountType: AccountCreateRequestAccountTypeEnum;
    /**
     *
     */
    initialBalance?: number;
    /**
     * ISO 4217 code. Omitted means AUD.
     */
    currency?: string;
    /**
     * Customer label, 1-40 characters. It must start with a letter or number and may contain letters, numbers, spaces, periods, apostrophes and hyphens. Omitted leaves the account unnamed.
     *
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
    Investment: 'INVESTMENT',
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
     */
    content: Array<AccountResponse>;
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
 * @interface AccountProduct
 */
export interface AccountProduct {
    /**
     *
     */
    code: AccountProductCodeEnum;
    /**
     *
     */
    name: string;
    /**
     *
     */
    summary: string;
    /**
     * Decimal fraction from ledger.eod.interest-rates. 0.0250 is 2.5% a year. Unlisted types are 0.
     */
    annualInterestRate: string;
    /**
     * Decimal from ledger.eod.monthly-fees, charged on the last business day in the account currency. A shortfall is waived into fee arrears and is not collected later. Unlisted types are 0.
     *
     */
    monthlyFee: string;
    /**
     * MONTH_END when the rate is positive. Posted down to the currency minor unit; the residue is carried.
     */
    interestPosting: AccountProductInterestPostingEnum;
    /**
     *
     */
    feePosting: AccountProductFeePostingEnum;
    /**
     * ACT/365 Fixed (actual days over a 365-day year, including leap years) when the rate is positive.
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
    Investment: 'INVESTMENT',
} as const;
export type AccountProductCodeEnum = typeof AccountProductCodeEnum[keyof typeof AccountProductCodeEnum];

/**
 * @export
 */
export const AccountProductInterestPostingEnum = {
    None: 'NONE',
    MonthEnd: 'MONTH_END',
} as const;
export type AccountProductInterestPostingEnum = typeof AccountProductInterestPostingEnum[keyof typeof AccountProductInterestPostingEnum];

/**
 * @export
 */
export const AccountProductFeePostingEnum = {
    None: 'NONE',
    MonthEnd: 'MONTH_END',
} as const;
export type AccountProductFeePostingEnum = typeof AccountProductFeePostingEnum[keyof typeof AccountProductFeePostingEnum];

/**
 * @export
 */
export const AccountProductAccrualBasisEnum = {
    None: 'NONE',
    Act365F: 'ACT_365F',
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
     */
    id?: number;
    /**
     *
     */
    userId?: number;
    /**
     * Bank State Branch, six digits without a hyphen. The same for every account at this bank.
     */
    bsb?: string;
    /**
     * Nine digits. Accounts opened before BSBs were introduced keep their 12-digit number.
     */
    accountNumber?: string;
    /**
     * Posted ledger balance. Negative on a credit card while money is owed.
     */
    balance?: number;
    /**
     * How far below zero the balance may go. Null unless the account is a credit card.
     */
    creditLimit?: number | null;
    /**
     * Sum of RESERVED movement reservations that debit this account.
     */
    heldAmount?: number;
    /**
     * Posted balance minus heldAmount, plus creditLimit on a credit card. This is what the customer can still spend.
     */
    availableBalance?: number;
    /**
     *
     */
    accountType?: string;
    /**
     *
     */
    currency?: string;
    /**
     *
     */
    status?: AccountStatus;
    /**
     * Customer label. Null when the account has none.
     */
    nickname?: string | null;
    /**
     *
     */
    createdAt?: string;
    /**
     *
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
    Closed: 'CLOSED',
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
     */
    totalAccounts?: number;
    /**
     *
     */
    activeAccounts?: number;
    /**
     *
     */
    totalBalance?: number;
    /**
     *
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
     */
    accountType?: AccountUpdateRequestAccountTypeEnum;
    /**
     *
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
    Investment: 'INVESTMENT',
} as const;
export type AccountUpdateRequestAccountTypeEnum = typeof AccountUpdateRequestAccountTypeEnum[keyof typeof AccountUpdateRequestAccountTypeEnum];

/**
 * @export
 */
export const AccountUpdateRequestStatusEnum = {
    Active: 'ACTIVE',
    Frozen: 'FROZEN',
    Closed: 'CLOSED',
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
     */
    accountId?: number;
    /**
     *
     */
    currency?: string;
    /**
     * Posted ledger balance.
     */
    balance?: number;
    /**
     * Sum of RESERVED movement reservations that debit this account.
     */
    heldAmount?: number;
    /**
     * Posted balance minus heldAmount.
     */
    availableBalance?: number;
    /**
     *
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
     */
    accountId: number;
    /**
     * As a fraction. 0.1999 is 19.99% a year.
     */
    annualRate: number;
    /**
     *
     */
    creditLimit: number;
    /**
     *
     */
    owing: number;
    /**
     *
     */
    available: number;
    /**
     *
     */
    lateFee: number;
    /**
     * True while the last due statement was not paid in full.
     */
    chargingInterest: boolean;
    /**
     * Interest accrued this month and not charged yet.
     */
    interestToDate: number;
    /**
     *
     */
    statement?: CreditCardStatement;
    /**
     * The latest 50 postings, newest first.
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
     */
    id: number;
    /**
     *
     */
    postedAt: string;
    /**
     * Negative for spending, interest and fees. Positive for repayments and refunds.
     */
    amount: number;
    /**
     * What posted it, for example MOVEMENT, CARD_INTEREST or CARD_LATE_FEE.
     */
    source: string;
    /**
     * Statement text. For a purchase, the merchant.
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
     */
    requestedLimit: number;
    /**
     * After tax.
     */
    monthlyIncome: number;
    /**
     * Living costs, rent or home loan, and other debts.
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
     */
    approved: boolean;
    /**
     * The largest limit this income and these expenses support. Below 1000 no card is offered.
     */
    maximumLimit: number;
    /**
     *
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
     */
    statementDate: string;
    /**
     *
     */
    dueDate: string;
    /**
     *
     */
    closingBalance: number;
    /**
     *
     */
    minimumDue: number;
    /**
     * Received since the statement date, refunds included.
     */
    paid: number;
    /**
     * Still to pay to clear the statement and avoid interest.
     */
    remaining: number;
    /**
     * Still to pay to avoid a late fee.
     */
    minimumRemaining: number;
    /**
     * Null until the due date has passed.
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
    Missed: 'MISSED',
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
     */
    businessDate: string;
    /**
     *
     */
    status: EodRunStatusEnum;
    /**
     *
     */
    accountsProcessed: number;
    /**
     * Accounts recorded in eod_exceptions for this date
     */
    exceptions: number;
    /**
     *
     */
    startedAt?: string;
    /**
     *
     */
    completedAt?: string;
    /**
     *
     */
    error?: string;
    /**
     * True when the date was already closed and nothing ran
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
    Failed: 'FAILED',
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
     */
    currency: string;
    /**
     *
     */
    postedBalance: string;
    /**
     *
     */
    heldAmount: string;
    /**
     *
     */
    availableBalance: string;
    /**
     *
     */
    asOf: string;
    /**
     *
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
     */
    accountId: number;
    /**
     *
     */
    currency: string;
    /**
     * Stored account balance (decimal string)
     */
    balance: string;
    /**
     * Balance derived from journal lines (decimal string)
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
     *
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
     */
    checkedAt: string;
    /**
     *
     */
    accountsChecked: number;
    /**
     *
     */
    driftCount: number;
    /**
     * Drifting accounts (may be truncated; driftCount is the full count)
     */
    drifts: Array<LedgerDrift>;
    /**
     *
     */
    trialBalanceBreaks: Array<TrialBalanceBreak>;
    /**
     * driftCount is 0 and there are no trial balance breaks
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
     */
    accountId: number;
    /**
     *
     */
    currency: string;
    /**
     *
     */
    balance: string;
    /**
     * Journal balance before the top-up
     */
    journalBalance: string;
    /**
     * Amount posted as GL_CONVERSION (decimal string; may be negative)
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
     */
    schemaVersion: PeriodStatementSchemaVersionEnum;
    /**
     *
     */
    accountId: number;
    /**
     *
     */
    period: StatementPeriod;
    /**
     *
     */
    currency: string;
    /**
     *
     */
    openingBalance: string;
    /**
     *
     */
    entries: Array<PostedEntry>;
    /**
     *
     */
    closingBalance: string;
    /**
     *
     */
    generatedAt: string;
}


/**
 * @export
 */
export const PeriodStatementSchemaVersionEnum = {
    NUMBER_2: 2,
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
     */
    id: number;
    /**
     *
     */
    operationId: string;
    /**
     *
     */
    amount: string;
    /**
     *
     */
    postedAt: string;
    /**
     *
     */
    source: string;
    /**
     * Statement text, when the movement carried one.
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
     */
    status?: string;
    /**
     *
     */
    key?: string;
    /**
     *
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
     */
    id: string;
    /**
     *
     */
    status: string;
    /**
     *
     */
    createdAt: string;
    /**
     *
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
     */
    items: Array<StatementJob>;
    /**
     *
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
     */
    start: string;
    /**
     * Exclusive UTC boundary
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
     */
    status: StatusUpdateRequestStatusEnum;
}


/**
 * @export
 */
export const StatusUpdateRequestStatusEnum = {
    Active: 'ACTIVE',
    Frozen: 'FROZEN',
    Closed: 'CLOSED',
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
     */
    currency: string;
    /**
     * Non-zero decimal string
     */
    debitsMinusCredits: string;
}
