package client

// Target is the deployment a request goes to. Most operations go through the frontend's server
// routes, as a browser does; the rest are operations no page offers, or that partners and
// machines call.
type Target string

const (
	Frontend      Target = "TARGET_BASE_URL"
	Gateway       Target = "API_GATEWAY_URL"
	OpenBanking   Target = "OPENBANKING_URL"
	AI            Target = "AI_SERVICE_URL"
	Notifications Target = "NOTIFICATION_SERVICE_URL"
	KYCAudit      Target = "KYC_AUDIT_URL"
)

// Operation is one API operation the simulator can call. ID is "<contract file>.<operationId>"
// for contracts/openapi and "<package>.<service>/<rpc>" for contracts/proto.
type Operation struct {
	ID     string
	Method string
	Path   string
	Target Target
	// Contract is the contract's "METHOD path" when the frontend route differs from it.
	Contract string
}

// Operations lists every operation the simulator calls. internal/journey's contract test fails when
// contracts/ has an operation that is neither here nor explained in journey.Uncalled.
var Operations = []Operation{
	// accounts
	{ID: "accounts.getExactBalances", Method: "GET", Path: "/api/v2/accounts/{accountId}/balances", Target: Frontend},
	{ID: "accounts.createPeriodStatement", Method: "POST", Path: "/api/v2/accounts/{accountId}/statement-jobs", Target: Frontend},
	{ID: "accounts.getPeriodStatement", Method: "GET", Path: "/api/v2/accounts/{accountId}/statement-jobs/{jobId}", Target: Frontend},
	{ID: "accounts.downloadPeriodStatement", Method: "GET", Path: "/api/v2/accounts/{accountId}/statement-jobs/{jobId}/download", Target: Frontend},
	{ID: "accounts.downloadPeriodStatementPdf", Method: "GET", Path: "/api/v2/accounts/{accountId}/statement-jobs/{jobId}/document", Target: Frontend},
	{ID: "accounts.listAccounts", Method: "GET", Path: "/api/v1/accounts", Target: Frontend},
	{ID: "accounts.createAccount", Method: "POST", Path: "/api/v1/accounts", Target: Frontend},
	{ID: "accounts.searchAccounts", Method: "GET", Path: "/api/v1/accounts/search", Target: Frontend},
	{ID: "accounts.summarizeAccounts", Method: "GET", Path: "/api/v1/accounts/summary", Target: Frontend},
	{ID: "accounts.listAccountProducts", Method: "GET", Path: "/api/v1/accounts/products", Target: Frontend},
	{ID: "accounts.applyForCreditCard", Method: "POST", Path: "/api/v1/accounts/credit-cards", Target: Frontend},
	{ID: "accounts.getCreditCard", Method: "GET", Path: "/api/v1/accounts/{accountId}/credit-card", Target: Frontend},
	{ID: "accounts.getAccount", Method: "GET", Path: "/api/v1/accounts/{accountId}", Target: Frontend},
	{ID: "accounts.updateAccount", Method: "PUT", Path: "/api/v1/accounts/{accountId}", Target: Frontend},
	{ID: "accounts.closeAccount", Method: "DELETE", Path: "/api/v1/accounts/{accountId}", Target: Frontend},
	{ID: "accounts.updateAccountNickname", Method: "PATCH", Path: "/api/v1/accounts/{accountId}/nickname", Target: Frontend},
	{ID: "accounts.updateAccountStatus", Method: "PATCH", Path: "/api/v1/accounts/{accountId}/status", Target: Frontend},
	{ID: "accounts.getAccountBalance", Method: "GET", Path: "/api/v1/accounts/{accountId}/balance", Target: Frontend},
	{ID: "accounts.updateAccountBalance", Method: "PUT", Path: "/api/v1/accounts/{accountId}/balance", Target: Gateway},
	{ID: "accounts.exportStatement", Method: "POST", Path: "/api/v1/accounts/{accountId}/export-statement", Target: Frontend},
	{ID: "accounts.createStatementJob", Method: "POST", Path: "/api/v1/accounts/{accountId}/statement-jobs", Target: Frontend},
	{ID: "accounts.listStatementJobs", Method: "GET", Path: "/api/v1/accounts/{accountId}/statement-jobs", Target: Frontend},
	{ID: "accounts.getStatementJob", Method: "GET", Path: "/api/v1/accounts/{accountId}/statement-jobs/{jobId}", Target: Frontend},
	{ID: "accounts.downloadStatementJob", Method: "GET", Path: "/api/v1/accounts/{accountId}/statement-jobs/{jobId}/download", Target: Frontend},
	{ID: "accounts.closeBusinessDate", Method: "POST", Path: "/api/v1/admin/ledger/eod/close", Target: Gateway},
	{ID: "accounts.getEodRun", Method: "GET", Path: "/api/v1/admin/ledger/eod/runs/{businessDate}", Target: Gateway},
	{ID: "accounts.reconcileLedger", Method: "GET", Path: "/api/v1/admin/ledger/reconciliation", Target: Gateway},
	{ID: "accounts.repairLedgerDrift", Method: "POST", Path: "/api/v1/admin/ledger/repair", Target: Gateway},

	// ai
	{ID: "ai.chat", Method: "POST", Path: "/api/v1/ai/chat", Target: Frontend, Contract: "POST /api/v1/chat"},
	{ID: "ai.listProviders", Method: "GET", Path: "/api/v1/ai/chat", Target: Frontend, Contract: "GET /api/v1/providers"},
	{ID: "ai.agentChat", Method: "POST", Path: "/api/v1/ai/chat", Target: Frontend, Contract: "POST /api/v1/agent/chat"},
	{ID: "ai.disputeResearch", Method: "POST", Path: "/api/v1/disputes/research", Target: AI},
	{ID: "ai.aiHealth", Method: "GET", Path: "/api/v1/health", Target: AI},
	{ID: "ai.listAgentPayments", Method: "GET", Path: "/api/v1/agent/payments", Target: Frontend},
	{ID: "ai.getAgentPayment", Method: "GET", Path: "/api/v1/agent/payments/{workflowId}", Target: Frontend},
	{ID: "ai.confirmAgentPayment", Method: "POST", Path: "/api/v1/agent/payments/{workflowId}/confirm", Target: Frontend},
	{ID: "ai.rejectAgentPayment", Method: "POST", Path: "/api/v1/agent/payments/{workflowId}/reject", Target: Frontend},
	{ID: "ai.opsAlertsWebhook", Method: "POST", Path: "/api/v1/ops/alerts", Target: AI},
	{ID: "ai.listOpsIncidents", Method: "GET", Path: "/api/v1/ops/incidents", Target: Frontend},
	{ID: "ai.getOpsIncident", Method: "GET", Path: "/api/v1/ops/incidents/{incidentId}", Target: Frontend},

	// disputes
	{ID: "disputes.fileDispute", Method: "POST", Path: "/api/v1/disputes", Target: Frontend},
	{ID: "disputes.listDisputes", Method: "GET", Path: "/api/v1/disputes", Target: Frontend},
	{ID: "disputes.getDispute", Method: "GET", Path: "/api/v1/disputes/{id}", Target: Frontend},
	{ID: "disputes.withdrawDispute", Method: "POST", Path: "/api/v1/disputes/{id}/withdraw", Target: Frontend},
	{ID: "disputes.respondToEvidence", Method: "POST", Path: "/api/v1/disputes/{id}/evidence-requests/{requestId}/response", Target: Frontend},
	{ID: "disputes.operationsQueue", Method: "GET", Path: "/api/v1/operations/disputes", Target: Frontend},
	{ID: "disputes.resolveDispute", Method: "POST", Path: "/api/v1/operations/disputes/{id}/resolve", Target: Frontend},
	{ID: "disputes.requestEvidence", Method: "POST", Path: "/api/v1/operations/disputes/{id}/evidence-requests", Target: Frontend},
	{ID: "disputes.approveDisputeResolution", Method: "POST", Path: "/api/v1/operations/disputes/{id}/resolution/approve", Target: Frontend},
	{ID: "disputes.rejectDisputeResolution", Method: "POST", Path: "/api/v1/operations/disputes/{id}/resolution/reject", Target: Frontend},
	{ID: "disputes.listAuditEvents", Method: "GET", Path: "/api/v1/operations/disputes/audit/events", Target: Gateway},
	{ID: "disputes.verifyAuditLog", Method: "GET", Path: "/api/v1/operations/disputes/audit/verify", Target: Gateway},

	// gateway
	{ID: "gateway.health", Method: "GET", Path: "/api/v1/health", Target: Gateway},
	{ID: "gateway.readiness", Method: "GET", Path: "/api/v1/health/ready", Target: Gateway},
	{ID: "gateway.liveness", Method: "GET", Path: "/api/v1/health/live", Target: Gateway},
	{ID: "gateway.healthz", Method: "GET", Path: "/api/v1/healthz", Target: Gateway},

	// knowledge
	{ID: "knowledge.health", Method: "GET", Path: "/api/v1/knowledge/health", Target: Gateway},
	{ID: "knowledge.listDocuments", Method: "GET", Path: "/api/v1/knowledge/documents", Target: Frontend},
	{ID: "knowledge.uploadDocument", Method: "POST", Path: "/api/v1/knowledge/documents", Target: Frontend},
	{ID: "knowledge.getDocument", Method: "GET", Path: "/api/v1/knowledge/documents/{documentId}", Target: Frontend},
	{ID: "knowledge.downloadDocument", Method: "GET", Path: "/api/v1/knowledge/documents/{documentId}/content", Target: Frontend},
	{ID: "knowledge.getDocumentExcerpt", Method: "GET", Path: "/api/v1/knowledge/documents/{documentId}/excerpt", Target: Frontend},
	{ID: "knowledge.searchKnowledge", Method: "POST", Path: "/api/v1/knowledge/search", Target: Frontend},

	// kyc-audit
	{ID: "kyc-audit.listKycAuditEvents", Method: "GET", Path: "/api/v1/operations/kyc/audit/events", Target: KYCAudit},
	{ID: "kyc-audit.verifyKycAuditLog", Method: "GET", Path: "/api/v1/operations/kyc/audit/verify", Target: KYCAudit},

	// notifications
	{ID: "notifications.listMyNotifications", Method: "GET", Path: "/api/v1/notifications", Target: Frontend, Contract: "GET /api/v1/notifications/me"},
	{ID: "notifications.listNotifications", Method: "GET", Path: "/api/v1/notifications", Target: Gateway},
	{ID: "notifications.unreadNotificationCount", Method: "GET", Path: "/api/v1/notifications/me/unread-count", Target: Gateway},
	{ID: "notifications.markNotificationsRead", Method: "POST", Path: "/api/v1/notifications/me/read", Target: Gateway},
	{ID: "notifications.listUserNotifications", Method: "GET", Path: "/api/v1/notifications/{user_id}", Target: Gateway},
	{ID: "notifications.notificationHealth", Method: "GET", Path: "/api/v1/health", Target: Notifications},

	// openbanking
	{ID: "openbanking.getHealth", Method: "GET", Path: "/api/v1/health", Target: OpenBanking},
	{ID: "openbanking.listRecipients", Method: "GET", Path: "/api/v1/openbanking/recipients", Target: Frontend},
	{ID: "openbanking.registerRecipient", Method: "POST", Path: "/api/v1/openbanking/recipients", Target: Gateway},
	{ID: "openbanking.createConsent", Method: "POST", Path: "/api/v1/openbanking/consents", Target: Frontend},
	{ID: "openbanking.listConsents", Method: "GET", Path: "/api/v1/openbanking/consents", Target: Frontend},
	{ID: "openbanking.amendConsent", Method: "PATCH", Path: "/api/v1/openbanking/consents/{id}", Target: Gateway},
	{ID: "openbanking.revokeConsent", Method: "POST", Path: "/api/v1/openbanking/consents/{id}/revoke", Target: Frontend},
	{ID: "openbanking.listDataAccess", Method: "GET", Path: "/api/v1/openbanking/consents/{id}/data-access", Target: Frontend},
	{ID: "openbanking.issueToken", Method: "POST", Path: "/cds-au/v1/token", Target: OpenBanking},
	{ID: "openbanking.listBankingAccounts", Method: "GET", Path: "/cds-au/v1/banking/accounts", Target: OpenBanking},
	{ID: "openbanking.listBankingBalances", Method: "GET", Path: "/cds-au/v1/banking/accounts/balances", Target: OpenBanking},
	{ID: "openbanking.getBankingAccountBalance", Method: "GET", Path: "/cds-au/v1/banking/accounts/{accountId}/balance", Target: OpenBanking},
	{ID: "openbanking.listBankingTransactions", Method: "GET", Path: "/cds-au/v1/banking/accounts/{accountId}/transactions", Target: OpenBanking},
	{ID: "openbanking.getBankingTransaction", Method: "GET", Path: "/cds-au/v1/banking/accounts/{accountId}/transactions/{transactionId}", Target: OpenBanking},

	// payments
	{ID: "payments.listPaymentReviews", Method: "GET", Path: "/api/v1/operations/payments/review", Target: Frontend},
	{ID: "payments.resolvePaymentReview", Method: "POST", Path: "/api/v1/operations/payments/{id}/resolutions", Target: Frontend},
	{ID: "payments.listPayments", Method: "GET", Path: "/api/v1/payments", Target: Frontend},
	{ID: "payments.initiatePayment", Method: "POST", Path: "/api/v1/payments", Target: Frontend},
	{ID: "payments.initiatePaymentsFromPain001", Method: "POST", Path: "/api/v1/payments/iso20022/pain001", Target: Gateway},
	{ID: "payments.getPayment", Method: "GET", Path: "/api/v1/payments/{id}", Target: Frontend},
	{ID: "payments.listDiscrepancies", Method: "GET", Path: "/api/v1/operations/payments/reconciliation", Target: Frontend},

	// transactions
	{ID: "transactions.submitMovement", Method: "POST", Path: "/api/v1/movements", Target: Frontend},
	{ID: "transactions.getMovement", Method: "GET", Path: "/api/v1/movements/{id}", Target: Frontend},
	{ID: "transactions.listTransactions", Method: "GET", Path: "/api/v1/transactions", Target: Frontend},
	{ID: "transactions.searchTransactions", Method: "GET", Path: "/api/v1/transactions/search", Target: Frontend},
	{ID: "transactions.recentTransactions", Method: "GET", Path: "/api/v1/transactions/recent", Target: Frontend},
	{ID: "transactions.summarizeTransactions", Method: "GET", Path: "/api/v1/transactions/summary", Target: Frontend},
	{ID: "transactions.spendingByCategory", Method: "GET", Path: "/api/v1/transactions/spending", Target: Frontend},
	{ID: "transactions.getTransaction", Method: "GET", Path: "/api/v1/transactions/{id}", Target: Frontend},
	{ID: "transactions.cancelTransaction", Method: "PATCH", Path: "/api/v1/transactions/{id}/cancel", Target: Frontend},
	{ID: "transactions.recategorizeTransaction", Method: "PATCH", Path: "/api/v1/transactions/{id}/category", Target: Frontend},
	{ID: "transactions.createTransaction", Method: "POST", Path: "/api/v1/transactions/create", Target: Frontend},
	{ID: "transactions.deposit", Method: "POST", Path: "/api/v1/transactions/deposit", Target: Frontend},
	{ID: "transactions.withdraw", Method: "POST", Path: "/api/v1/transactions/withdraw", Target: Frontend},
	{ID: "transactions.transfer", Method: "POST", Path: "/api/v1/transactions/transfer", Target: Frontend},
	{ID: "transactions.listPayees", Method: "GET", Path: "/api/v1/transactions/payees", Target: Frontend},
	{ID: "transactions.createPayee", Method: "POST", Path: "/api/v1/transactions/payees", Target: Frontend},
	{ID: "transactions.checkPayeeName", Method: "POST", Path: "/api/v1/transactions/payees/name-check", Target: Frontend},
	{ID: "transactions.listScheduledPayments", Method: "GET", Path: "/api/v1/transactions/scheduled-payments", Target: Frontend},
	{ID: "transactions.createScheduledPayment", Method: "POST", Path: "/api/v1/transactions/scheduled-payments", Target: Frontend},
	{ID: "transactions.cancelScheduledPayment", Method: "DELETE", Path: "/api/v1/transactions/scheduled-payments/{scheduledPaymentId}", Target: Frontend},
	{ID: "transactions.deletePayee", Method: "DELETE", Path: "/api/v1/transactions/payees/{payeeId}", Target: Frontend},
	{ID: "transactions.getBiller", Method: "GET", Path: "/api/v1/transactions/billers/{billerCode}", Target: Frontend},
	{ID: "transactions.payPayee", Method: "POST", Path: "/api/v1/transactions/payments", Target: Frontend},
	{ID: "transactions.createMandate", Method: "POST", Path: "/api/v1/transactions/mandates", Target: Frontend},
	{ID: "transactions.listMandates", Method: "GET", Path: "/api/v1/transactions/mandates", Target: Frontend},
	{ID: "transactions.getMandate", Method: "GET", Path: "/api/v1/transactions/mandates/{mandateId}", Target: Gateway},
	{ID: "transactions.revokeMandate", Method: "POST", Path: "/api/v1/transactions/mandates/{mandateId}/revoke", Target: Frontend},
	{ID: "transactions.createMandateConfirmation", Method: "POST", Path: "/api/v1/transactions/mandates/{mandateId}/confirmations", Target: Gateway},
	{ID: "transactions.createAgentPayment", Method: "POST", Path: "/api/v1/transactions/mandates/{mandateId}/payments", Target: Gateway},
	{ID: "transactions.listMandatePayments", Method: "GET", Path: "/api/v1/transactions/mandates/{mandateId}/payments", Target: Frontend},
	{ID: "transactions.createFxQuote", Method: "POST", Path: "/api/v1/transactions/fx/quotes", Target: Frontend},
	{ID: "transactions.listHeldTransfers", Method: "GET", Path: "/api/v1/transactions/admin/held", Target: Frontend},
	{ID: "transactions.releaseHeldTransfer", Method: "POST", Path: "/api/v1/transactions/admin/{id}/release", Target: Frontend},
	{ID: "transactions.rejectHeldTransfer", Method: "POST", Path: "/api/v1/transactions/admin/{id}/reject", Target: Frontend},
	{ID: "transactions.getHeldReviewContext", Method: "GET", Path: "/api/v1/transactions/admin/{id}/review-context", Target: Frontend},
	{ID: "transactions.getHeldAiReview", Method: "GET", Path: "/api/v1/transactions/admin/{id}/ai-review", Target: Frontend},

	// users
	{ID: "users.register", Method: "POST", Path: "/api/v1/users/register", Target: Frontend},
	{ID: "users.login", Method: "POST", Path: "/api/v1/users/login", Target: Frontend},
	{ID: "users.refresh", Method: "POST", Path: "/api/v1/users/refresh", Target: Frontend},
	{ID: "users.logout", Method: "DELETE", Path: "/api/v1/users/refresh", Target: Frontend, Contract: "POST /api/v1/users/logout"},
	{ID: "users.getProfile", Method: "GET", Path: "/api/v1/users/profile", Target: Frontend},
	{ID: "users.updateProfile", Method: "PATCH", Path: "/api/v1/users/profile", Target: Frontend},
	{ID: "users.checkUsername", Method: "GET", Path: "/api/v1/users/check-username", Target: Frontend},
	{ID: "users.checkEmail", Method: "GET", Path: "/api/v1/users/check-email", Target: Frontend},

	// gRPC methods the frontend calls on the customer's behalf
	{ID: "kyc.v1.Kyc/Apply", Method: "POST", Path: "/api/v1/kyc", Target: Frontend},
	{ID: "kyc.v1.Kyc/GetStatus", Method: "GET", Path: "/api/v1/kyc", Target: Frontend},
	{ID: "kyc.v1.Kyc/Queue", Method: "GET", Path: "/api/v1/operations/kyc", Target: Frontend},
	{ID: "kyc.v1.Kyc/Decide", Method: "POST", Path: "/api/v1/operations/kyc", Target: Frontend},
	{ID: "cards.v1.Cards/IssueCard", Method: "POST", Path: "/api/v1/cards", Target: Frontend},
	{ID: "cards.v1.Cards/ListCards", Method: "GET", Path: "/api/v1/cards", Target: Frontend},
	{ID: "cards.v1.Cards/SetCardStatus", Method: "PATCH", Path: "/api/v1/cards", Target: Frontend},
	{ID: "cards.v1.Cards/Authorize", Method: "POST", Path: "/api/v1/cards/authorize", Target: Frontend},
}

var operationByID = func() map[string]Operation {
	byID := make(map[string]Operation, len(Operations))
	for _, op := range Operations {
		byID[op.ID] = op
	}
	return byID
}()
