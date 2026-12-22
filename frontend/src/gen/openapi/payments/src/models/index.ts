/* tslint:disable */
/* eslint-disable */
/**
 *
 * @export
 * @interface Discrepancy
 */
export interface Discrepancy {
    /**
     *
     */
    businessDate?: string;
    /**
     *
     */
    recordNumber?: number;
    /**
     *
     */
    paymentId?: string;
    /**
     *
     */
    outcome?: string;
    /**
     *
     */
    expectedAmountMinor?: number;
    /**
     *
     */
    observedAmountMinor?: number;
    /**
     *
     */
    observedReference?: string;
}
/**
 *
 * @export
 * @interface Pain001Error
 */
export interface Pain001Error {
    /**
     *
     */
    code: Pain001ErrorCodeEnum;
    /**
     *
     */
    detail: string;
}


/**
 * @export
 */
export const Pain001ErrorCodeEnum = {
    InvalidPain001: 'INVALID_PAIN001',
} as const;
export type Pain001ErrorCodeEnum = typeof Pain001ErrorCodeEnum[keyof typeof Pain001ErrorCodeEnum];

/**
 *
 * @export
 * @interface Pain001Payment
 */
export interface Pain001Payment {
    /**
     *
     */
    endToEndId: string;
    /**
     *
     */
    paymentId: string;
    /**
     *
     */
    status: string;
}
/**
 *
 * @export
 * @interface Payment
 */
export interface Payment {
    /**
     *
     */
    id?: string;
    /**
     *
     */
    instruction?: PaymentInstruction;
    /**
     * SCHEDULED is held until requestedExecutionDate and is not sent to clearing. REVIEW_REQUIRED can retain the hold. SETTLED requires durable account posting.
     *
     */
    status?: string;
    /**
     * The pain.001 ReqdExctnDt. Absent for payments accepted through the JSON API.
     */
    requestedExecutionDate?: string;
    /**
     *
     */
    clearingReference?: string;
    /**
     *
     */
    createdAt?: string;
    /**
     *
     */
    settlementBusinessDate?: string;
}
/**
 *
 * @export
 * @interface PaymentInstruction
 */
export interface PaymentInstruction {
    /**
     *
     */
    accountId: number;
    /**
     *
     */
    destination: string;
    /**
     *
     */
    amountMinor: number;
    /**
     * Person or business to sanctions-screen in addition to the destination. A match on either declines the payment, so a destination of SCREEN000001 is declined whatever the name.
     */
    creditorName?: string;
    /**
     * ISO 18245 code sent to fraud screening. Omitted means PAYMENTS_FRAUD_MCC.
     */
    merchantCategory?: string;
    /**
     * Unstructured remittance, the same text as pain.001 RmtInf/Ustrd (lines of up to 140 characters, joined with a space). Runs of whitespace become one space. Omitted means none.
     */
    remittanceInformation?: string;
}
/**
 *
 * @export
 * @interface PaymentResolution
 */
export interface PaymentResolution {
    /**
     *
     */
    id: string;
    /**
     *
     */
    status: PaymentResolutionStatusEnum;
}


/**
 * @export
 */
export const PaymentResolutionStatusEnum = {
    Pending: 'PENDING',
    Applied: 'APPLIED',
} as const;
export type PaymentResolutionStatusEnum = typeof PaymentResolutionStatusEnum[keyof typeof PaymentResolutionStatusEnum];

/**
 *
 * @export
 * @interface PaymentResolutionRequest
 */
export interface PaymentResolutionRequest {
    /**
     *
     */
    expectedRevision: number;
    /**
     *
     */
    evidenceId: string;
    /**
     *
     */
    action: PaymentResolutionRequestActionEnum;
    /**
     *
     */
    reason: string;
}


/**
 * @export
 */
export const PaymentResolutionRequestActionEnum = {
    ConfirmSettlement: 'CONFIRM_SETTLEMENT',
    ConfirmRejection: 'CONFIRM_REJECTION',
} as const;
export type PaymentResolutionRequestActionEnum = typeof PaymentResolutionRequestActionEnum[keyof typeof PaymentResolutionRequestActionEnum];

/**
 *
 * @export
 * @interface PaymentReview
 */
export interface PaymentReview {
    /**
     *
     */
    paymentId: string;
    /**
     *
     */
    revision: number;
    /**
     *
     */
    status: string;
    /**
     *
     */
    ageSeconds: number;
    /**
     *
     */
    reason: string;
    /**
     *
     */
    currency: PaymentReviewCurrencyEnum;
    /**
     *
     */
    heldAmountMinor: number;
    /**
     *
     */
    clearingReference?: string;
    /**
     *
     */
    resolution?: PaymentResolution;
    /**
     *
     */
    evidence: Array<PaymentReviewEvidence>;
}


/**
 * @export
 */
export const PaymentReviewCurrencyEnum = {
    Aud: 'AUD',
} as const;
export type PaymentReviewCurrencyEnum = typeof PaymentReviewCurrencyEnum[keyof typeof PaymentReviewCurrencyEnum];

/**
 *
 * @export
 * @interface PaymentReviewError
 */
export interface PaymentReviewError {
    /**
     *
     */
    code: string;
}
/**
 *
 * @export
 * @interface PaymentReviewEvidence
 */
export interface PaymentReviewEvidence {
    /**
     *
     */
    id: string;
    /**
     *
     */
    kind: PaymentReviewEvidenceKindEnum;
    /**
     *
     */
    amountMinor: number;
    /**
     *
     */
    currency: PaymentReviewEvidenceCurrencyEnum;
    /**
     *
     */
    clearingReference: string;
    /**
     *
     */
    receivedAt: string;
    /**
     *
     */
    businessDate?: string;
}


/**
 * @export
 */
export const PaymentReviewEvidenceKindEnum = {
    Accepted: 'ACCEPTED',
    Settled: 'SETTLED',
    Rejected: 'REJECTED',
} as const;
export type PaymentReviewEvidenceKindEnum = typeof PaymentReviewEvidenceKindEnum[keyof typeof PaymentReviewEvidenceKindEnum];

/**
 * @export
 */
export const PaymentReviewEvidenceCurrencyEnum = {
    Aud: 'AUD',
} as const;
export type PaymentReviewEvidenceCurrencyEnum = typeof PaymentReviewEvidenceCurrencyEnum[keyof typeof PaymentReviewEvidenceCurrencyEnum];
