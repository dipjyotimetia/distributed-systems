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
     * @type {number}
     * @memberof AuditEvent
     */
    seq: number;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    hashAlg: string;
    /**
     *
     * @type {number}
     * @memberof AuditEvent
     */
    actorId: number;
    /**
     *
     * @type {Array<string>}
     * @memberof AuditEvent
     */
    actorRoles: Array<string>;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    action: string;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    subjectType: string;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    subjectId: string;
    /**
     * Subject state before the action (any JSON), or null
     * @type {any}
     * @memberof AuditEvent
     */
    before: any | null;
    /**
     * Subject state after the action (any JSON), or null
     * @type {any}
     * @memberof AuditEvent
     */
    after: any | null;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    requestId: string;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    traceId: string;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    occurredAt: string;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
     */
    prevHash: string;
    /**
     *
     * @type {string}
     * @memberof AuditEvent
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
     * @type {Array<AuditEvent>}
     * @memberof AuditEventPage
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
     * @type {boolean}
     * @memberof AuditVerifyReport
     */
    ok: boolean;
    /**
     * Number of events verified
     * @type {number}
     * @memberof AuditVerifyReport
     */
    checked: number;
    /**
     * Present only when ok is false
     * @type {number}
     * @memberof AuditVerifyReport
     */
    firstBrokenSeq?: number;
    /**
     * Present only when ok is false
     * @type {string}
     * @memberof AuditVerifyReport
     */
    reason?: string;
    /**
     * When the chain was actually checked (may predate the request, see the cache note)
     * @type {string}
     * @memberof AuditVerifyReport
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
     * @type {boolean}
     * @memberof DisputeCase
     */
    evidenceEnabled?: boolean;
    /**
     * OPERATOR_REVIEW, WAITING_FOR_EVIDENCE, CLOSED, or (operators only) AWAITING_APPROVAL
     * @type {string}
     * @memberof DisputeCase
     */
    investigationStage?: string;
    /**
     *
     * @type {EvidenceRequest}
     * @memberof DisputeCase
     */
    evidenceRequest?: EvidenceRequest;
    /**
     *
     * @type {number}
     * @memberof DisputeCase
     */
    id?: number;
    /**
     *
     * @type {number}
     * @memberof DisputeCase
     */
    transferId?: number;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    reason?: string;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    reasonCode?: DisputeCaseReasonCodeEnum;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    status?: string;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    createdAt?: string;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    escalatedAt?: string;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    resolvedAt?: string;
    /**
     *
     * @type {string}
     * @memberof DisputeCase
     */
    resolution?: string;
    /**
     *
     * @type {any}
     * @memberof DisputeCase
     */
    aiDraft?: any | null;
    /**
     *
     * @type {PendingResolution}
     * @memberof DisputeCase
     */
    pendingResolution?: PendingResolution;
    /**
     * Authoritative amount of the disputed transaction, in integer minor units of
     * `currency`, copied from the transactions service when the dispute was opened.
     * This is the amount the four-eyes threshold is applied to. Absent for disputes
     * opened before it was recorded, or when the transactions service could not state
     * one; the four-eyes policy then requires a second operator.
     *
     * @type {number}
     * @memberof DisputeCase
     */
    amountMinor?: number;
    /**
     * ISO 4217 code of `amountMinor`. Present exactly when `amountMinor` is.
     * @type {string}
     * @memberof DisputeCase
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
    Other: 'OTHER'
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
     * @type {Array<DisputeCase>}
     * @memberof DisputePage
     */
    items: Array<DisputeCase>;
    /**
     *
     * @type {boolean}
     * @memberof DisputePage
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
     * @type {string}
     * @memberof ErrorMessage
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
     * @type {string}
     * @memberof EvidenceRequest
     */
    id?: string;
    /**
     *
     * @type {string}
     * @memberof EvidenceRequest
     */
    prompt?: string;
    /**
     *
     * @type {number}
     * @memberof EvidenceRequest
     */
    requestedBy?: number;
    /**
     *
     * @type {string}
     * @memberof EvidenceRequest
     */
    requestedAt?: string;
    /**
     *
     * @type {string}
     * @memberof EvidenceRequest
     */
    response?: string;
    /**
     *
     * @type {number}
     * @memberof EvidenceRequest
     */
    respondedBy?: number;
    /**
     *
     * @type {string}
     * @memberof EvidenceRequest
     */
    respondedAt?: string;
    /**
     *
     * @type {string}
     * @memberof EvidenceRequest
     */
    deadline?: string;
    /**
     *
     * @type {string}
     * @memberof EvidenceRequest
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
     * @type {string}
     * @memberof EvidenceText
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
     * @type {number}
     * @memberof FileDisputeRequest
     */
    transferId: number;
    /**
     *
     * @type {string}
     * @memberof FileDisputeRequest
     */
    reason: string;
    /**
     * Optional classification. Omitted means the customer did not choose one.
     * @type {string}
     * @memberof FileDisputeRequest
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
    Other: 'OTHER'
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
     * @type {string}
     * @memberof PendingResolution
     */
    resolution: string;
    /**
     *
     * @type {number}
     * @memberof PendingResolution
     */
    proposedBy: number;
    /**
     *
     * @type {string}
     * @memberof PendingResolution
     */
    proposedAt: string;
    /**
     * Amount the proposing operator declared. Informational and audited only; never used to route the approval.
     * @type {number}
     * @memberof PendingResolution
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
     * @type {string}
     * @memberof ResolutionRequest
     */
    resolution: string;
    /**
     *
     * @type {number}
     * @memberof ResolutionRequest
     */
    amountMinor?: number;
}
