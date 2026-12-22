/* tslint:disable */
/* eslint-disable */
/**
 *
 * @export
 * @interface AuditEvent
 */
export interface AuditEvent {
    /**
     *
     */
    seq: number;
    /**
     *
     */
    hashAlg: string;
    /**
     *
     */
    actorId: number;
    /**
     *
     */
    actorRoles: Array<string>;
    /**
     *
     */
    action: string;
    /**
     *
     */
    subjectType: string;
    /**
     *
     */
    subjectId: string;
    /**
     * Subject state before the action (any JSON), or null
     */
    before: any | null;
    /**
     * Subject state after the action (any JSON), or null
     */
    after: any | null;
    /**
     *
     */
    requestId: string;
    /**
     *
     */
    traceId: string;
    /**
     *
     */
    occurredAt: string;
    /**
     *
     */
    prevHash: string;
    /**
     *
     */
    hash: string;
}
/**
 *
 * @export
 * @interface AuditEventPage
 */
export interface AuditEventPage {
    /**
     *
     */
    items: Array<AuditEvent>;
}
/**
 *
 * @export
 * @interface AuditVerifyReport
 */
export interface AuditVerifyReport {
    /**
     *
     */
    ok: boolean;
    /**
     * Number of events verified
     */
    checked: number;
    /**
     * Present only when ok is false
     */
    firstBrokenSeq?: number;
    /**
     * Present only when ok is false
     */
    reason?: string;
    /**
     * When the chain was actually checked (may predate the request, see the cache note)
     */
    verifiedAt: string;
}
/**
 *
 * @export
 * @interface DisputeCase
 */
export interface DisputeCase {
    /**
     *
     */
    evidenceEnabled?: boolean;
    /**
     * OPERATOR_REVIEW, WAITING_FOR_EVIDENCE, CLOSED, or (operators only) AWAITING_APPROVAL
     */
    investigationStage?: string;
    /**
     *
     */
    evidenceRequest?: EvidenceRequest;
    /**
     *
     */
    id?: number;
    /**
     *
     */
    transferId?: number;
    /**
     *
     */
    reason?: string;
    /**
     *
     */
    reasonCode?: DisputeCaseReasonCodeEnum;
    /**
     *
     */
    status?: string;
    /**
     *
     */
    createdAt?: string;
    /**
     *
     */
    escalatedAt?: string;
    /**
     *
     */
    resolvedAt?: string;
    /**
     *
     */
    resolution?: string;
    /**
     *
     */
    aiDraft?: any | null;
    /**
     *
     */
    pendingResolution?: PendingResolution;
    /**
     * Authoritative amount of the disputed transaction, in integer minor units of
     * `currency`, copied from the transactions service when the dispute was opened.
     * This is the amount the four-eyes threshold is applied to. Absent for disputes
     * opened before it was recorded, or when the transactions service could not state
     * one; the four-eyes policy then requires a second operator.
     *
     */
    amountMinor?: number;
    /**
     * ISO 4217 code of `amountMinor`. Present exactly when `amountMinor` is.
     */
    currency?: string;
}


/**
 * @export
 */
export const DisputeCaseReasonCodeEnum = {
    Unauthorized: 'UNAUTHORIZED',
    Duplicate: 'DUPLICATE',
    NotReceived: 'NOT_RECEIVED',
    NotAsDescribed: 'NOT_AS_DESCRIBED',
    Cancelled: 'CANCELLED',
    Other: 'OTHER',
} as const;
export type DisputeCaseReasonCodeEnum = typeof DisputeCaseReasonCodeEnum[keyof typeof DisputeCaseReasonCodeEnum];

/**
 *
 * @export
 * @interface DisputePage
 */
export interface DisputePage {
    /**
     *
     */
    items: Array<DisputeCase>;
    /**
     *
     */
    hasMore: boolean;
}
/**
 *
 * @export
 * @interface ErrorMessage
 */
export interface ErrorMessage {
    /**
     *
     */
    message: string;
}
/**
 *
 * @export
 * @interface EvidenceRequest
 */
export interface EvidenceRequest {
    /**
     *
     */
    id?: string;
    /**
     *
     */
    prompt?: string;
    /**
     *
     */
    requestedBy?: number;
    /**
     *
     */
    requestedAt?: string;
    /**
     *
     */
    response?: string;
    /**
     *
     */
    respondedBy?: number;
    /**
     *
     */
    respondedAt?: string;
    /**
     *
     */
    deadline?: string;
    /**
     *
     */
    closedAt?: string;
}
/**
 *
 * @export
 * @interface EvidenceText
 */
export interface EvidenceText {
    /**
     *
     */
    text: string;
}
/**
 *
 * @export
 * @interface FileDisputeRequest
 */
export interface FileDisputeRequest {
    /**
     *
     */
    transferId: number;
    /**
     *
     */
    reason: string;
    /**
     * Optional classification. Omitted means the customer did not choose one.
     */
    reasonCode?: FileDisputeRequestReasonCodeEnum;
}


/**
 * @export
 */
export const FileDisputeRequestReasonCodeEnum = {
    Unauthorized: 'UNAUTHORIZED',
    Duplicate: 'DUPLICATE',
    NotReceived: 'NOT_RECEIVED',
    NotAsDescribed: 'NOT_AS_DESCRIBED',
    Cancelled: 'CANCELLED',
    Other: 'OTHER',
} as const;
export type FileDisputeRequestReasonCodeEnum = typeof FileDisputeRequestReasonCodeEnum[keyof typeof FileDisputeRequestReasonCodeEnum];

/**
 *
 * @export
 * @interface PendingResolution
 */
export interface PendingResolution {
    /**
     *
     */
    resolution: string;
    /**
     *
     */
    proposedBy: number;
    /**
     *
     */
    proposedAt: string;
    /**
     * Amount the proposing operator declared. Informational and audited only; never used to route the approval.
     */
    amountMinor?: number;
}
/**
 *
 * @export
 * @interface ResolutionRequest
 */
export interface ResolutionRequest {
    /**
     *
     */
    resolution: string;
    /**
     *
     */
    amountMinor?: number;
}
