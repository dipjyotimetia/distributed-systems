package journey

import (
	"net/http"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/events"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/recording"
)

// Apply sends an identity check. References decide the path: a document number is approved by the
// screen, REJECT is declined, and anything else waits for an operator.
func (t *T) Apply(c *Customer, documentReference string) *client.Response {
	return t.Do(c.Session, "kyc.v1.Kyc/Apply", Call{Body: M{"fullName": "Sam Simulated", "documentReference": documentReference}})
}

func (t *T) Verify(c *Customer) {
	if t.Do(c.Session, "kyc.v1.Kyc/GetStatus", Call{}).Get("status") == "APPROVED" {
		return
	}
	t.Apply(c, "AU1234567")
	t.Poll(c.Session, "kyc.v1.Kyc/GetStatus", Call{}, "status", "APPROVED")
}

func kyc(t *T) {
	t.Verify(t.Customer())
	declined := t.Join()
	t.Apply(declined, "REJECT")
	t.Poll(declined.Session, "kyc.v1.Kyc/GetStatus", Call{}, "status", "REJECTED")
}

func kycReview(t *T) {
	operator := t.Operator()
	var last client.Var
	for _, decision := range []struct{ action, status string }{{"APPROVE", "APPROVED"}, {"REJECT", "REJECTED"}} {
		c := t.Join()
		application := t.Apply(c, "MANUAL-REVIEW").Ref("id")
		last = application
		t.Poll(operator, "kyc.v1.Kyc/Queue", Call{}, "cases")
		decided := t.Do(operator, "kyc.v1.Kyc/Decide", Call{Body: M{"caseId": application, "approve": decision.action == "APPROVE", "action": decision.action}})
		if decided.Get("pendingApproval") == "true" {
			t.Do(t.SecondOperator(), "kyc.v1.Kyc/Decide", Call{Body: M{"caseId": application, "approve": true, "action": "APPROVE_PROPOSAL", "expectedProposedBy": decided.Ref("proposedBy")}})
		}
		t.Poll(c.Session, "kyc.v1.Kyc/GetStatus", Call{}, "status", decision.status)
	}
	if t.Has(client.KYCAudit, "identity check audit") {
		t.Do(operator, "kyc-audit.listKycAuditEvents", Call{Query: M{"subjectType": "kyc_case", "subjectId": last, "limit": 5}})
		t.Equal("identity check audit chain", t.Do(operator, "kyc-audit.verifyKycAuditLog", Call{}).Get("ok"), true)
	}
}

func cards(t *T) {
	c := t.Customer()
	t.Verify(c)
	card := t.Do(c.Session, "cards.v1.Cards/IssueCard", Call{Body: M{"accountId": c.Everyday}}).Ref("token")
	buy := func(amount string) Call {
		return Call{Body: M{"cardToken": card, "idempotencyKey": client.UUID(), "amount": amount, "merchant": pick([]string{"Corner Cafe", "Metro Grocer", "City Rail"})}}
	}
	before := t.Balance(c, c.Everyday)
	coffee := buy("5.50")
	approved := t.Do(c.Session, "cards.v1.Cards/Authorize", coffee)
	t.Equal("purchase", approved.Get("approved"), true)
	t.Equal("authorisation of the retry", t.Do(c.Session, "cards.v1.Cards/Authorize", coffee).Get("id"), approved.Get("id"))
	if !t.env.Traffic {
		t.Equal("balance after one purchase sent twice (cents)", t.Balance(c, c.Everyday), before-550)
	}
	t.Check(t.Do(c.Session, "cards.v1.Cards/Authorize", buy("49999.00")).Get("approved") != "true", "a purchase above every limit was approved")
	t.Do(c.Session, "cards.v1.Cards/SetCardStatus", Call{Body: M{"cardToken": card, "status": "CARD_STATUS_FROZEN"}})
	frozen, err := c.Do(t, "cards.v1.Cards/Authorize", buy("4.00"))
	t.Check(frozen != nil && (err != nil || frozen.Get("approved") != "true"), "a frozen card was charged")
	t.Do(c.Session, "cards.v1.Cards/SetCardStatus", Call{Body: M{"cardToken": card, "status": "CARD_STATUS_ACTIVE"}})
	t.Check(len(t.Do(c.Session, "cards.v1.Cards/ListCards", Call{}).List("cards")) > 0, "the card is not listed")
}

// Dispute pays someone and disputes the payment.
func (t *T) Dispute(c *Customer, amount int) *client.Response {
	transfer := t.Do(c.Session, "transactions.transfer", Call{Headers: M{"Idempotency-Key": client.UUID()},
		Body: M{"fromAccountId": c.Everyday, "toAccountId": c.Savings, "amount": amount, "description": "Disputed payment"}})
	return t.Do(c.Session, "disputes.fileDispute", Call{Body: M{"transferId": transfer.Ref("id"), "reason": "I do not recognise this payment", "reasonCode": "UNAUTHORIZED"}})
}

func disputes(t *T) {
	c := t.Customer()
	dispute := M{"id": t.Dispute(c, 12).Ref("id")}
	t.Do(c.Session, "disputes.listDisputes", Call{})
	t.Equal("dispute", t.Do(c.Session, "disputes.getDispute", Call{Path: dispute}).Get("status"), "OPEN")
	t.Equal("dispute", t.Do(c.Session, "disputes.withdrawDispute", Call{Path: dispute, Body: M{}}).Get("status"), "WITHDRAWN")
}

func disputeReview(t *T) {
	operator := t.Operator()
	c := t.Customer()
	filed := t.Dispute(c, 14)
	dispute := M{"id": filed.Ref("id")}
	t.Do(operator, "disputes.operationsQueue", Call{})
	if token := t.env.Config.Credentials["DISPUTES_INTERNAL_TOKEN"]; token != "" && t.Has(client.AI, "dispute research") {
		t.Do(operator, "ai.disputeResearch", Call{Headers: M{"X-Internal-Token": client.Credential("DISPUTES_INTERNAL_TOKEN", token)}, Body: M{"caseId": filed.Ref("id"), "wait": true}})
	}
	asked := t.Do(operator, "disputes.requestEvidence", Call{Path: dispute, Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"text": "Please send the receipt."}})
	t.Do(c.Session, "disputes.respondToEvidence", Call{Path: M{"id": filed.Ref("id"), "requestId": asked.Ref("id")}, Headers: M{"Idempotency-Key": client.UUID()},
		Body: M{"text": "I have no receipt because I did not make this payment."}})
	t.Resolve(c, dispute, 1400)

	// A larger case, which a deployment with a four-eyes threshold sends to a second operator.
	large := M{"id": t.Dispute(c, 900).Ref("id")}
	proposed := t.Do(operator, "disputes.resolveDispute", Call{Path: large, Body: M{"resolution": "Refund in full", "amountMinor": 90000}})
	switch {
	case proposed.Get("status") == "RESOLVED":
		t.Note("second approval not run: this deployment has no four-eyes threshold at or below AUD 900")
	case !t.HasSecondOperator():
		t.Note("second approval not run: SIM_SECOND_OPERATOR_USERNAME is not set")
	default:
		t.Do(t.SecondOperator(), "disputes.rejectDisputeResolution", Call{Path: large, Body: M{}})
		t.Resolve(c, large, 90000)
	}
	if t.Has(client.Gateway, "dispute audit") {
		t.Do(operator, "disputes.listAuditEvents", Call{Query: M{"subjectType": "dispute", "subjectId": filed.Ref("id"), "limit": 5}})
		t.Equal("dispute audit chain", t.Do(operator, "disputes.verifyAuditLog", Call{}).Get("ok"), true)
	}
}

// Resolve closes a dispute, with the second operator's approval when the bank asks for one.
func (t *T) Resolve(c *Customer, dispute M, amountMinor int) {
	resolved := t.Do(t.Operator(), "disputes.resolveDispute", Call{Path: dispute, Body: M{"resolution": "Refunded after review", "amountMinor": amountMinor}})
	if resolved.Get("status") != "RESOLVED" {
		t.Do(t.SecondOperator(), "disputes.approveDisputeResolution", Call{Path: dispute, Body: M{}})
	}
	t.Poll(c.Session, "disputes.getDispute", Call{Path: dispute}, "status", "RESOLVED")
}

// heldTransfer sends a transfer large enough to be held, twice, and has an operator release one
// and refuse the other. The held event is what starts the AI reviewer.
func heldTransfer(t *T) {
	operator := t.Operator()
	c := t.Customer()
	hold := func() client.Var {
		t.Do(c.Session, "transactions.deposit", Call{Body: M{"accountId": c.Everyday, "amount": 10500, "description": "House sale"}, Want: []int{200, 201}})
		held := t.Do(c.Session, "transactions.transfer", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday, "toAccountId": c.Savings, "amount": 10000, "description": "Large transfer"}, Want: []int{200, 201, 202}})
		t.Equal("large transfer", held.Get("status"), "HELD")
		return held.Ref("id")
	}
	first := hold()
	t.TransactionEvent(first, "HELD")
	t.Do(operator, "transactions.listHeldTransfers", Call{Query: M{"limit": 50}})
	path := M{"id": first}
	t.Do(operator, "transactions.getHeldReviewContext", Call{Path: path, Want: []int{200, 403}})
	patience := settle
	if t.env.Traffic {
		patience = 15 * time.Second // an operator does not wait for the assistant
	}
	review, err := operator.Poll(t, "transactions.getHeldAiReview", Call{Path: path}, patience, "riskLevel")
	if err != nil || review.Status != http.StatusOK {
		t.Note("the AI reviewer has not commented on transfer %s", first)
	}
	t.Equal("released transfer", t.Do(operator, "transactions.releaseHeldTransfer", Call{Path: path, Body: M{}}).Get("status"), "COMPLETED")
	t.TransactionEvent(first, "COMPLETED")
	second := hold()
	refused := t.Do(operator, "transactions.rejectHeldTransfer", Call{Path: M{"id": second}, Body: M{}})
	t.Check(refused.Get("status") != "HELD" && refused.Get("status") != "COMPLETED", "a refused transfer is %s", refused.Get("status"))
	t.TransactionEvent(second, refused.Get("status"))
}

func ledgerOperations(t *T) {
	t.Need(client.Gateway)
	operator := t.Operator()
	report := t.Do(operator, "accounts.reconcileLedger", Call{})
	t.Check(report.Get("consistent") == "true", "the ledger does not reconcile: %s", report.Raw)
	t.Do(operator, "accounts.repairLedgerDrift", Call{Body: M{}})
	// A manual adjustment works only on the operator's own accounts, and must stay in balance too.
	own := t.Do(operator, "accounts.createAccount", Call{Body: M{"accountType": "SAVINGS", "currency": "AUD", "initialBalance": 0}}).Ref("id")
	t.Do(operator, "accounts.updateAccountBalance", Call{Path: M{"accountId": own}, Body: M{"balance": 25}})
	t.Equal("ledger after an adjustment is consistent", t.Do(operator, "accounts.reconcileLedger", Call{}).Get("consistent"), true)
	t.Do(operator, "accounts.updateAccountBalance", Call{Path: M{"accountId": own}, Body: M{"balance": 0}})
	t.Do(operator, "accounts.closeAccount", Call{Path: M{"accountId": own}})
	// The contract says 403. The service sends its error page through its own login check, which
	// turns the reply into a 401.
	t.Do(t.Customer().Session, "accounts.reconcileLedger", Call{Want: []int{http.StatusUnauthorized, http.StatusForbidden}})
}

// endOfDay closes a business date. Closing is final, so it runs only when named.
func endOfDay(t *T) {
	t.Need(client.Gateway)
	operator := t.Operator()
	closed := t.Do(operator, "accounts.closeBusinessDate", Call{Query: M{"businessDate": client.Date(-1)}, Body: M{}, Want: []int{200, 202, 409}})
	if closed.Status == http.StatusConflict {
		t.Skip("yesterday cannot be closed: %s", closed.Raw)
	}
	t.Poll(operator, "accounts.getEodRun", Call{Path: M{"businessDate": client.Date(-1)}}, "status", "COMPLETED")
}

func incidents(t *T) {
	t.Need(client.AI)
	operator := t.Operator()
	name := client.Sprintf("Simulated%s", client.Username())
	accepted := t.Do(operator, "ai.opsAlertsWebhook", Call{Headers: M{"Authorization": client.Sprintf("Bearer %s", t.Credential("OPS_WEBHOOK_TOKEN"))}, Body: M{
		"version": "4", "status": "firing", "alerts": []any{M{"status": "firing", "startsAt": client.Instant(-time.Minute), "fingerprint": client.UUID(),
			"labels": M{"alertname": name, "severity": "warning", "service": "transactions-service"}, "annotations": M{"summary": "Simulated alert"}}}}})
	incident := M{"incidentId": accepted.Ref("started.0")}
	t.Do(operator, "ai.listOpsIncidents", Call{Query: M{"limit": 5}})
	t.Poll(operator, "ai.getOpsIncident", Call{Path: incident}, "status", "COMPLETED")
}

func health(t *T) {
	visitor := t.env.Client.Session("probe")
	for _, group := range []struct {
		target     client.Target
		operations []string
	}{
		{client.Gateway, []string{"gateway.health", "gateway.healthz", "gateway.readiness", "gateway.liveness"}},
		{client.AI, []string{"ai.aiHealth"}},
		{client.OpenBanking, []string{"openbanking.getHealth"}},
		{client.Notifications, []string{"notifications.notificationHealth"}},
	} {
		if t.Has(group.target, "health") {
			for _, operation := range group.operations {
				t.Do(visitor, operation, Call{})
			}
		}
	}
}

// mistakes are the errors customers and scripts really make. Each must be refused with its own status.
func mistakes(t *T) {
	c := t.Customer()
	stranger := t.env.Client.Session("stranger")
	for _, wrong := range []struct {
		session   *client.Session
		operation string
		call      Call
	}{
		{stranger, "users.login", Call{Body: M{"usernameOrEmail": c.Username, "password": "not-the-password"}, Want: []int{401}}},
		{stranger, "accounts.listAccounts", Call{Want: []int{401}}},
		{c.Session, "accounts.getAccount", Call{Path: M{"accountId": 999999999}, Want: []int{403, 404}}},
		{c.Session, "transactions.withdraw", Call{Body: M{"accountId": c.Everyday, "amount": 19000, "description": "More than I have"}, Want: []int{400, 409, 422}}},
		{c.Session, "transactions.deposit", Call{Body: M{"accountId": c.Everyday, "amount": -5, "description": "Negative"}, Want: []int{400}}},
		{c.Session, "transactions.submitMovement", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"type": "TRANSFER", "fromAccountId": c.Everyday, "toAccountId": c.Savings,
			"money": M{"currency": "AUD", "amount": "1.001"}}, Want: []int{400, 422}}},
	} {
		t.Do(wrong.session, wrong.operation, wrong.call)
	}
}

// duplicateDelivery republishes a real event unchanged, as an at-least-once broker may, and
// checks that the customer still has one notification for it.
func duplicateDelivery(t *T) {
	if t.env.Events == nil {
		t.Skip("KAFKA_BROKERS is not set")
	}
	c := t.Customer()
	deposit := t.Do(c.Session, "transactions.deposit", Call{Body: M{"accountId": c.Everyday, "amount": 33, "description": "Delivered twice"}})
	event, _ := t.TransactionEvent(deposit.Ref("id"), "COMPLETED")
	t.Poll(c.Session, "notifications.listMyNotifications", Call{Query: M{"limit": 100}}, "0.transaction_id", deposit.Ref("id"))
	count := func() int {
		return len(t.Do(c.Session, "notifications.listMyNotifications", Call{Query: M{"limit": 100}}).List(""))
	}
	before := count()
	t.Publish(event.Record, event.Record)
	t.Equal("notifications after the event was delivered three times", count(), before)
}

// Publish puts records on their topic and waits until the notification service has read them.
func (t *T) Publish(records ...recording.Kafka) {
	publisher, err := events.NewPublisher(t.env.Config.Kafka)
	t.must(err)
	defer publisher.Close()
	_, err = publisher.Publish(t, records, events.Options{RunID: client.UUID().String()})
	t.must(err)
	t.must(publisher.WaitConsumed(t, []string{notificationGroup}, []string{records[0].Topic}, settle))
}

const notificationGroup = "notification-service"

// poisonEvent sends a record no consumer can read, then a deposit, to show one bad record does not
// stop the notifications behind it. It leaves a quarantined record, so it runs only when named.
func poisonEvent(t *T) {
	if t.env.Events == nil {
		t.Skip("KAFKA_BROKERS is not set")
	}
	t.Publish(recording.Kafka{Topic: events.TransactionEvents, Key: []byte("simulated-poison"), Value: []byte("not avro and not json")})
	notifications(t)
}

// outboundPayments needs the payments overlay, with clearing.
func outboundPayments(t *T) {
	c := t.Customer()
	pay := func(destination, outcome string) {
		call := Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"accountId": c.Everyday, "destination": destination, "amountMinor": 1250,
			"creditorName": "Outside Payee", "remittanceInformation": "Invoice 42"}}
		first := t.Do(c.Session, "payments.initiatePayment", call)
		t.Equal("payment id of the retry", t.Do(c.Session, "payments.initiatePayment", call).Get("id"), first.Get("id"))
		t.Poll(c.Session, "payments.getPayment", Call{Path: M{"id": first.Ref("id")}}, "status", outcome)
		t.Event(events.PaymentEvents, "payment event", func(e events.Event) bool {
			return e.Field("paymentId") == first.Get("id") && e.Field("status") == outcome
		})
	}
	pay("OUTSIDE00001", "SETTLED")
	pay("REJECT000001", "REJECTED") // the clearing simulator refuses this destination
	t.Do(c.Session, "payments.listPayments", Call{})
	if t.Has(client.Gateway, "pain.001 file") {
		t.Do(c.Session, "payments.initiatePaymentsFromPain001", Call{Encoding: client.XML, Headers: M{"Idempotency-Key": client.UUID()}, Body: pain001(c.Everyday)})
	}
	operator := t.Operator()
	t.Do(operator, "payments.listDiscrepancies", Call{})
	reviews := t.Do(operator, "payments.listPaymentReviews", Call{})
	if reviews.Get("0.evidence.0.id") == "" {
		t.Note("payment resolution not run: no payment with evidence is waiting for review")
		return
	}
	t.Do(operator, "payments.resolvePaymentReview", Call{Path: M{"id": reviews.Ref("0.paymentId")}, Headers: M{"Idempotency-Key": client.UUID()}, Body: M{
		"expectedRevision": reviews.Ref("0.revision"), "evidenceId": reviews.Ref("0.evidence.0.id"), "action": "CONFIRM_REJECTION", "reason": "Rejected by the clearing house"}, Want: []int{200, 202, 409}})
}

func pain001(account client.Var) client.Var {
	id := client.Username() // a message id has at most 35 characters
	return client.Sprintf(`<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09"><CstmrCdtTrfInitn>
<GrpHdr><MsgId>%s</MsgId><CreDtTm>%s</CreDtTm><NbOfTxs>1</NbOfTxs><InitgPty><Nm>Sam Simulated</Nm></InitgPty></GrpHdr>
<PmtInf><PmtInfId>P1</PmtInfId><PmtMtd>TRF</PmtMtd><ReqdExctnDt><Dt>%s</Dt></ReqdExctnDt><Dbtr><Nm>Sam Simulated</Nm></Dbtr>
<DbtrAcct><Id><Othr><Id>%s</Id></Othr></Id></DbtrAcct><DbtrAgt><FinInstnId/></DbtrAgt>
<CdtTrfTxInf><PmtId><EndToEndId>E1</EndToEndId></PmtId><Amt><InstdAmt Ccy="AUD">7.25</InstdAmt></Amt>
<Cdtr><Nm>Outside Payee</Nm></Cdtr><CdtrAcct><Id><Othr><Id>OUTSIDE00001</Id><SchmeNm><Prtry>CLEARING_DEST</Prtry></SchmeNm></Othr></Id></CdtrAcct></CdtTrfTxInf></PmtInf>
</CstmrCdtTrfInitn></Document>`, id, client.Instant(0), client.Date(0), account)
}
