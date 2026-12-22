package journey

import (
	"fmt"
	"net/http"
	"slices"
	"time"

	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/client"
	"github.com/dipjyotimetia/distributed-systems/simulation-client/internal/events"
)

// All lists every journey, in the order an acceptance run uses.
var All = []Journey{
	{Name: "identity", Run: identity, Weight: 4},
	{Name: "accounts", Run: accounts, Weight: 6},
	{Name: "browse", Run: browse, Weight: 30},
	{Name: "money", Run: money, Weight: 25},
	{Name: "ledger-movement", Run: ledgerMovement, Weight: 5},
	{Name: "foreign-exchange", Run: foreignExchange, Weight: 3},
	{Name: "payees", Run: payees, Weight: 8},
	{Name: "scheduled-payments", Run: scheduledPayments, Weight: 2},
	{Name: "statements", Run: statements, Weight: 3},
	{Name: "credit-card", Run: creditCard, Weight: 1},
	{Name: "kyc", Run: kyc, Weight: 2},
	{Name: "cards", Run: cards, Weight: 6},
	{Name: "disputes", Run: disputes, Weight: 2},
	{Name: "notifications", Run: notifications, Weight: 6},
	{Name: "knowledge", Run: knowledge, Weight: 2},
	{Name: "assistant", Run: assistant, Weight: 3},
	{Name: "agent-payment", Run: agentPayment, Weight: 1},
	{Name: "mandates", Run: mandates, Weight: 1},
	{Name: "data-sharing", Run: dataSharing, Weight: 1},
	{Name: "held-transfer", Run: heldTransfer, Weight: 1},
	{Name: "kyc-review", Run: kycReview, Weight: 1},
	{Name: "dispute-review", Run: disputeReview, Weight: 1},
	{Name: "ledger-operations", Run: ledgerOperations},
	{Name: "incidents", Run: incidents},
	{Name: "health", Run: health, Weight: 1},
	{Name: "mistakes", Run: mistakes},
	{Name: "duplicate-delivery", Run: duplicateDelivery},
	{Name: "outbound-payments", Run: outboundPayments, OptIn: true},
	{Name: "poison-event", Run: poisonEvent, OptIn: true},
	{Name: "end-of-day", Run: endOfDay, OptIn: true},
}

func identity(t *T) {
	c := t.Join()
	t.Equal("availability of a taken username", t.Do(c.Session, "users.checkUsername", Call{Query: M{"username": c.Username}}).Get("available"), false)
	t.Equal("availability of a new email", t.Do(c.Session, "users.checkEmail", Call{Query: M{"email": client.Sprintf("%s@example.test", client.Username())}}).Get("available"), true)
	t.Equal("profile", t.Do(c.Session, "users.getProfile", Call{}).Get("data.username"), c.Username)
	updated := t.Do(c.Session, "users.updateProfile", Call{Body: M{"legalName": "Sam Simulated", "phone": "+61400000000",
		"addressLine1": "1 Example Street", "locality": "Sydney", "region": "NSW", "postalCode": "2000", "country": "AU"}})
	t.Equal("legal name", updated.Get("data.legalName"), "Sam Simulated")
	t.Do(c.Session, "users.refresh", Call{})
	t.Do(c.Session, "users.getProfile", Call{})
	t.Do(c.Session, "users.logout", Call{})
	t.Do(c.Session, "users.getProfile", Call{Want: []int{http.StatusUnauthorized}})
}

func accounts(t *T) {
	c := t.Customer()
	products := t.Do(c.Session, "accounts.listAccountProducts", Call{})
	t.Check(len(products.List("")) > 0, "no account products are offered")
	opened := t.Open(c, "SAVINGS", "AUD", 0)
	id := opened.Ref("id")
	path := M{"accountId": id}
	t.Equal("nickname", t.Do(c.Session, "accounts.updateAccountNickname", Call{Path: path, Body: M{"nickname": "Holiday"}}).Get("nickname"), "Holiday")
	found := t.Do(c.Session, "accounts.searchAccounts", Call{Query: M{"q": opened.Ref("accountNumber")}})
	t.Equal("account found by number", found.Get("content.0.id"), id)
	t.Do(c.Session, "accounts.summarizeAccounts", Call{})
	t.Equal("opening balance", t.Cents(t.Do(c.Session, "accounts.getAccountBalance", Call{Path: path}).Get("balance")), 0)
	exact := t.Do(c.Session, "accounts.getExactBalances", Call{Path: path})
	t.Check(exact.JSON != nil, "exact balances are empty")
	t.Do(c.Session, "accounts.updateAccount", Call{Path: path, Body: M{"accountType": "SAVINGS", "status": "ACTIVE"}, Want: []int{200, 403}})
	t.Equal("status", t.Do(c.Session, "accounts.updateAccountStatus", Call{Path: path, Body: M{"status": "FROZEN"}}).Get("status"), "FROZEN")
	t.Equal("status", t.Do(c.Session, "accounts.updateAccountStatus", Call{Path: path, Body: M{"status": "ACTIVE"}}).Get("status"), "ACTIVE")
	t.Do(c.Session, "accounts.closeAccount", Call{Path: path})
}

func browse(t *T) {
	c := t.Customer()
	t.Do(c.Session, "accounts.listAccounts", Call{})
	t.Do(c.Session, "accounts.getAccount", Call{Path: M{"accountId": c.Everyday}})
	t.Do(c.Session, "transactions.recentTransactions", Call{Query: M{"limit": 10}})
	t.Do(c.Session, "transactions.listTransactions", Call{Query: M{"accountId": c.Everyday, "size": 20}})
	t.Do(c.Session, "transactions.summarizeTransactions", Call{})
	t.Do(c.Session, "transactions.spendingByCategory", Call{Query: M{"start": client.Date(-30), "end": client.Date(0)}})
	t.Do(c.Session, "transactions.searchTransactions", Call{Query: M{"q": "coffee"}})
}

var purchases = []struct{ merchant, category, note string }{
	{"5411", "GROCERIES", "Weekly groceries"}, {"5814", "DINING", "Coffee and lunch"}, {"4111", "TRANSPORT", "Train fare"},
	{"5912", "HEALTH", "Pharmacy"}, {"5732", "SHOPPING", "Headphones"}, {"7832", "ENTERTAINMENT", "Cinema"},
}

// money moves money in, out and between accounts, retries the transfer as an impatient browser
// does, and checks that the balance moved once and that each movement reached Kafka.
func money(t *T) {
	c := t.Customer()
	salary := t.Do(c.Session, "transactions.deposit", Call{Body: M{"accountId": c.Everyday, "amount": Amount(200, 900), "description": "Salary", "category": "INCOME"}})
	t.Equal("deposit", salary.Get("status"), "COMPLETED")
	bought := pick(purchases)
	spent := t.Do(c.Session, "transactions.withdraw", Call{Body: M{"accountId": c.Everyday, "amount": Amount(5, 80), "description": bought.note,
		"merchantCategoryCode": bought.merchant, "category": bought.category}})
	t.Equal("withdrawal", spent.Get("status"), "COMPLETED")

	amount := Amount(10, 120)
	before := t.Balance(c, c.Savings)
	transfer := Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday, "toAccountId": c.Savings, "amount": amount, "description": "To savings"}}
	first := t.Do(c.Session, "transactions.transfer", transfer)
	second := t.Do(c.Session, "transactions.transfer", transfer)
	t.Equal("transfer", first.Get("status"), "COMPLETED")
	t.Equal("transfer id of the retry", second.Get("id"), first.Get("id"))
	if !t.env.Traffic { // a returning customer may have another session open
		t.Equal("savings after one transfer sent twice (cents)", t.Balance(c, c.Savings), before+t.Cents(amount))
	}
	t.Equal("transaction", t.Do(c.Session, "transactions.getTransaction", Call{Path: M{"id": first.Ref("id")}}).Get("status"), "COMPLETED")
	changed := t.Do(c.Session, "transactions.recategorizeTransaction", Call{Path: M{"id": spent.Ref("id")}, Body: M{"category": "OTHER"}})
	t.Equal("category", changed.Get("category"), "OTHER")
	t.Do(c.Session, "transactions.createTransaction", Call{Body: M{"accountId": c.Everyday, "type": "DEPOSIT", "amount": 20, "currency": "AUD", "description": "Refund"}})
	// A completed transaction can no longer be cancelled.
	t.Do(c.Session, "transactions.cancelTransaction", Call{Path: M{"id": first.Ref("id")}, Want: []int{400, 409, 422}})
	for _, moved := range []*client.Response{salary, spent, first} {
		if event, ok := t.TransactionEvent(moved.Ref("id"), "COMPLETED"); ok {
			t.Equal("transaction event's user", event.Field("user_id"), c.ID)
			t.Equal("transaction event's type", event.Field("transaction_type"), moved.Get("type"))
		}
	}
}

// ledgerMovement uses the exact-money API and follows the movement through its lifecycle topic.
func ledgerMovement(t *T) {
	c := t.Customer()
	call := Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"type": "TRANSFER", "fromAccountId": c.Everyday, "toAccountId": c.Savings,
		"money": M{"currency": "AUD", "amount": Amount(1, 40)}, "description": "Exact transfer"}}
	first := t.Do(c.Session, "transactions.submitMovement", call)
	t.Equal("movement id of the retry", t.Do(c.Session, "transactions.submitMovement", call).Get("id"), first.Get("id"))
	posted := t.Poll(c.Session, "transactions.getMovement", Call{Path: M{"id": first.Ref("id")}}, "status", "POSTED")
	t.Equal("movement amount", posted.Get("money.amount"), first.Get("money.amount"))
	t.Event(events.MovementLifecycle, "movement event", func(e events.Event) bool {
		return e.Field("movementId") == first.Get("id") && e.Field("status") == "POSTED"
	})
}

func foreignExchange(t *T) {
	c := t.Customer()
	travel := t.Open(c, "SAVINGS", "USD", 0).Ref("id")
	quote := t.Do(c.Session, "transactions.createFxQuote", Call{Body: M{"sourceCurrency": "AUD", "targetCurrency": "USD", "sourceAmount": "100.00"}})
	transfer := t.Do(c.Session, "transactions.transfer", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday, "toAccountId": travel,
		"amount": 100, "quoteId": quote.Ref("quoteId"), "description": "Travel money"}})
	t.Equal("converted amount (cents)", t.Cents(transfer.Get("fxConvertedAmount")), t.Cents(quote.Get("targetAmount")))
	t.Equal("USD balance (cents)", t.Balance(c, travel), t.Cents(quote.Get("targetAmount")))
	if event, ok := t.TransactionEvent(transfer.Ref("id"), "COMPLETED"); ok {
		t.Equal("event's quote", event.Field("fx_quote_id"), quote.Get("quoteId"))
	}
}

// billers are codes from the bank's BPAY directory.
var billers = []string{"104521", "118903", "127746"}

func payees(t *T) {
	c := t.Customer()
	friend := t.NewFriend()
	details := t.Do(friend.Session, "accounts.getAccount", Call{Path: M{"accountId": friend.Everyday}})
	bsb, number := details.Ref("bsb"), details.Ref("accountNumber")

	checked := t.Do(c.Session, "transactions.checkPayeeName", Call{Body: M{"name": "Robin Friend", "bsb": bsb, "accountNumber": number}})
	t.Equal("name check", checked.Get("result"), "MATCH")
	person := t.Do(c.Session, "transactions.createPayee", Call{Body: M{"rail": "ACCOUNT", "name": "Robin Friend", "bsb": bsb, "accountNumber": number}})
	before := t.Balance(friend, friend.Everyday)
	pay := Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday, "payeeId": person.Ref("id"), "amount": "25.50", "reference": "Dinner"}}
	paid := t.Do(c.Session, "transactions.payPayee", pay)
	t.Equal("payment id of the retry", t.Do(c.Session, "transactions.payPayee", pay).Get("id"), paid.Get("id"))
	t.Equal("friend's balance (cents)", t.Balance(friend, friend.Everyday), before+2550)

	biller := pick(billers)
	t.Check(t.Do(c.Session, "transactions.getBiller", Call{Path: M{"billerCode": biller}}).Get("name") != "", "biller %s has no name", biller)
	bill := t.Do(c.Session, "transactions.createPayee", Call{Body: M{"rail": "BPAY", "billerCode": biller, "crn": client.BillReference()}})
	t.Do(c.Session, "transactions.payPayee", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday, "payeeId": bill.Ref("id"), "amount": "84.50"}})
	payID := t.Do(c.Session, "transactions.createPayee", Call{Body: M{"rail": "PAYID", "name": "Alex Payid", "payId": client.Sprintf("%s@example.test", client.Username())}})
	t.Do(c.Session, "transactions.payPayee", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday, "payeeId": payID.Ref("id"), "amount": "12.00", "reference": "Thanks"}})
	t.Check(len(t.Do(c.Session, "transactions.listPayees", Call{}).List("")) >= 3, "saved payees are missing from the list")
	for _, payee := range []*client.Response{person, bill, payID} {
		t.Do(c.Session, "transactions.deletePayee", Call{Path: M{"payeeId": payee.Ref("id")}})
	}
	t.TransactionEvent(paid.Ref("id"), "COMPLETED")
}

// NewFriend registers another customer with a legal name, for payments between people.
func (t *T) NewFriend() *Customer {
	friend := t.Join()
	t.Do(friend.Session, "users.updateProfile", Call{Body: M{"legalName": "Robin Friend"}})
	return friend
}

func scheduledPayments(t *T) {
	c := t.Customer()
	bill := t.Do(c.Session, "transactions.createPayee", Call{Body: M{"rail": "BPAY", "billerCode": pick(billers), "crn": client.BillReference()}})
	plan := t.Do(c.Session, "transactions.createScheduledPayment", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday,
		"payeeId": bill.Ref("id"), "amount": "45.00", "frequency": "MONTHLY", "startDate": client.Date(7), "endDate": client.Date(200)}})
	t.Equal("scheduled payment", plan.Get("status"), "ACTIVE")
	t.Check(len(t.Do(c.Session, "transactions.listScheduledPayments", Call{}).List("")) > 0, "the scheduled payment is not listed")
	t.Do(c.Session, "transactions.cancelScheduledPayment", Call{Path: M{"scheduledPaymentId": plan.Ref("id")}})

	if !t.env.Traffic { // a returning customer may have other plans in the list
		t.PayToday(c, bill.Ref("id"))
	}
	t.Do(c.Session, "transactions.deletePayee", Call{Path: M{"payeeId": bill.Ref("id")}})
}

// PayToday schedules a payment dated today and waits for the bank to make it without the customer.
func (t *T) PayToday(c *Customer, payee client.Var) {
	before := t.Balance(c, c.Everyday)
	due := t.Do(c.Session, "transactions.createScheduledPayment", Call{Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"fromAccountId": c.Everyday,
		"payeeId": payee, "amount": "15.00", "frequency": "ONCE", "startDate": client.Date(0)}})
	// Nothing else is active, and the newest of the rest is first.
	made := t.Poll(c.Session, "transactions.listScheduledPayments", Call{}, "0.lastRun.outcome")
	t.Equal("first scheduled payment", made.Get("0.id"), due.Get("id"))
	t.Equal("payment due today", made.Get("0.lastRun.outcome"), "PAID")
	t.Equal("one-off payment after it was made", made.Get("0.status"), "FINISHED")
	t.Equal("balance after the payment due today (cents)", t.Balance(c, c.Everyday), before-1500)
}

func statements(t *T) {
	c := t.Customer()
	account := M{"accountId": c.Everyday}
	queued := t.Do(c.Session, "accounts.createStatementJob", Call{Path: account, Headers: M{"Idempotency-Key": client.UUID()}, Body: M{}})
	job := M{"accountId": c.Everyday, "jobId": queued.Ref("id")}
	t.Poll(c.Session, "accounts.getStatementJob", Call{Path: job}, "status", "READY")
	t.Do(c.Session, "accounts.listStatementJobs", Call{Path: account})
	t.Check(len(t.Do(c.Session, "accounts.downloadStatementJob", Call{Path: job}).Raw) > 0, "the statement file is empty")

	// A period can't start before the bank began keeping postings, which on a new stack is moments ago.
	known := t.Do(c.Session, "accounts.getExactBalances", Call{Path: account})
	period := t.Do(c.Session, "accounts.createPeriodStatement", Call{Path: account, Headers: M{"Idempotency-Key": client.UUID()}, Body: M{"start": known.Ref("postingCoverageStart"), "end": known.Ref("asOf")}})
	job = M{"accountId": c.Everyday, "jobId": period.Ref("id")}
	t.Poll(c.Session, "accounts.getPeriodStatement", Call{Path: job}, "status", "READY")
	t.Check(len(t.Do(c.Session, "accounts.downloadPeriodStatement", Call{Path: job}).Raw) > 0, "the statement file is empty")
	pdf := t.Do(c.Session, "accounts.downloadPeriodStatementPdf", Call{Path: job})
	t.Check(len(pdf.Raw) > 4 && string(pdf.Raw[:4]) == "%PDF", "the statement document is not a PDF")
	t.Do(c.Session, "accounts.exportStatement", Call{Path: account, Body: M{}})
}

func creditCard(t *T) {
	c := t.Customer()
	card := t.Do(c.Session, "accounts.applyForCreditCard", Call{Body: M{"requestedLimit": 3000, "monthlyIncome": 8000, "monthlyExpenses": 2500}})
	id := card.Ref("account.id")
	path := M{"accountId": id}
	owing := func() int64 {
		return t.Cents(t.Do(c.Session, "accounts.getCreditCard", Call{Path: path}).Get("owing"))
	}
	t.Equal("owing on a new card (cents)", owing(), 0)
	t.Verify(c)
	plastic := t.Do(c.Session, "cards.v1.Cards/IssueCard", Call{Body: M{"accountId": id}}).Ref("token")
	bought := t.Do(c.Session, "cards.v1.Cards/Authorize", Call{Body: M{"cardToken": plastic, "idempotencyKey": client.UUID(), "amount": "42.50", "merchant": "Metro Grocer"}})
	t.Equal("purchase on credit", bought.Get("approved"), true)
	t.Equal("owing after the purchase (cents)", owing(), 4250)
	t.Do(c.Session, "transactions.transfer", Call{Headers: M{"Idempotency-Key": client.UUID()},
		Body: M{"fromAccountId": c.Everyday, "toAccountId": id, "amount": "42.50", "description": "Card repayment"}})
	t.Equal("owing after the repayment (cents)", owing(), 0)
}

func notifications(t *T) {
	c := t.Customer()
	deposit := t.Do(c.Session, "transactions.deposit", Call{Body: M{"accountId": c.Everyday, "amount": Amount(1, 30), "description": "Gift"}})
	inbox := t.Poll(c.Session, "notifications.listMyNotifications", Call{Query: M{"limit": 100}}, "0.transaction_id", deposit.Ref("id"))
	t.Equal("notification", inbox.Get("0.status"), "COMPLETED")
	if !t.Has(client.Gateway, "read receipts") {
		return
	}
	t.Do(c.Session, "notifications.listNotifications", Call{Query: M{"limit": 5}, Want: []int{200, 403}})
	t.Do(c.Session, "notifications.listUserNotifications", Call{Path: M{"user_id": c.ID}})
	t.Check(t.Do(c.Session, "notifications.unreadNotificationCount", Call{}).Get("unread") != "0", "nothing is unread after a deposit")
	t.Do(c.Session, "notifications.markNotificationsRead", Call{Body: M{"ids": []any{inbox.Ref("0.id")}}})
	t.Equal("read flag", t.Do(c.Session, "notifications.listMyNotifications", Call{Query: M{"limit": 100}}).Get("0.read"), true)
}

func knowledge(t *T) {
	c := t.Customer()
	document := t.Do(c.Session, "knowledge.uploadDocument", Call{Encoding: client.Multipart, Body: M{"title": "Receipt", "docType": "OTHER",
		"file": "Receipt from the corner store. Two coffees and a sandwich, paid by card."}})
	path := M{"documentId": document.Ref("id")}
	t.Do(c.Session, "knowledge.listDocuments", Call{})
	t.Equal("document", t.Do(c.Session, "knowledge.getDocument", Call{Path: path}).Get("title"), "Receipt")
	t.Check(len(t.Do(c.Session, "knowledge.downloadDocument", Call{Path: path}).Raw) > 0, "the document is empty")
	t.Do(c.Session, "knowledge.getDocumentExcerpt", Call{Path: path, Query: M{"maxChars": 200}})
	t.Do(c.Session, "knowledge.searchKnowledge", Call{Body: M{"query": "coffee receipt", "limit": 3}})
	if t.Has(client.Gateway, "knowledge health") {
		t.Do(c.Session, "knowledge.health", Call{})
	}
}

var questions = []string{"What can you see?", "What is my account balance?", "Montre-moi mes transactions", "Am I spending too much this month?", "What is the dispute policy?"}

func assistant(t *T) {
	c := t.Customer()
	t.Check(len(t.Do(c.Session, "ai.listProviders", Call{}).List("")) > 0, "no assistant providers")
	answers := t.Do(c.Session, "ai.chat", Call{Body: M{"message": pick(questions), "locale": pick([]string{"en-AU", "fr-FR", "ja-JP"})}})
	t.Check(answers.Get("results.0.message") != "", "the assistant did not answer")
	agent := t.Do(c.Session, "ai.agentChat", Call{Body: M{"message": "Hello, what can you help me with?", "mode": "agent", "wait": true}})
	t.Check(agent.Get("reply") != "", "the agent did not answer")
}

// Mandate lets the agent pay from the everyday account to savings.
func (t *T) Mandate(c *Customer, stepUp string) *client.Response {
	return t.Do(c.Session, "transactions.createMandate", Call{Body: M{"fromAccountId": c.Everyday, "payeeAccountIds": []any{c.Savings}, "currency": "AUD",
		"maxAmountPerPayment": "50.00", "maxTotalAmount": "200.00", "maxUses": 5, "stepUpThreshold": stepUp,
		"validUntil": client.Instant(24 * time.Hour), "purpose": "Regular savings"}})
}

// agentPayment asks the assistant to pay, and answers its two confirmation requests: yes, then no.
func agentPayment(t *T) {
	c := t.Customer()
	mandate := t.Mandate(c, "5.00").Ref("id")
	ask := func(amount string) client.Var {
		known := len(t.Do(c.Session, "ai.listAgentPayments", Call{}).List(""))
		t.Do(c.Session, "ai.agentChat", Call{Body: M{"message": client.Sprintf("pay "+amount+" AUD to %s using mandate %s", c.Savings, mandate), "mode": "agent", "wait": true}})
		list := t.Do(c.Session, "ai.listAgentPayments", Call{})
		t.Check(len(list.List("")) > known, "the agent did not propose a payment")
		return list.Ref("0.workflowId")
	}
	confirmed := M{"workflowId": ask("25.00")}
	t.Poll(c.Session, "ai.getAgentPayment", Call{Path: confirmed}, "status", "AWAITING_CONFIRMATION")
	t.Do(c.Session, "ai.confirmAgentPayment", Call{Path: confirmed, Body: M{}})
	t.Poll(c.Session, "ai.getAgentPayment", Call{Path: confirmed}, "status", "EXECUTED")
	declined := M{"workflowId": ask("30.00")}
	t.Poll(c.Session, "ai.getAgentPayment", Call{Path: declined}, "status", "AWAITING_CONFIRMATION")
	t.Do(c.Session, "ai.rejectAgentPayment", Call{Path: declined, Body: M{}})
	t.Poll(c.Session, "ai.getAgentPayment", Call{Path: declined}, "status", "REJECTED_BY_CUSTOMER")
	t.Equal("payments made with the mandate", len(t.Do(c.Session, "transactions.listMandatePayments", Call{Path: M{"mandateId": mandate}}).List("")), 1)
}

// mandates pays as an agent would, straight at the API, including the step-up confirmation.
func mandates(t *T) {
	t.Need(client.Gateway)
	c := t.Customer()
	path := M{"mandateId": t.Mandate(c, "20.00").Ref("id")}
	t.Do(c.Session, "transactions.listMandates", Call{})
	run := client.UUID()
	small := t.Do(c.Session, "transactions.createAgentPayment", Call{Path: path, Headers: M{"Idempotency-Key": client.UUID()},
		Body: M{"toAccountId": c.Savings, "amount": "10.00", "currency": "AUD", "agentRunId": run}})
	t.TransactionEvent(small.Ref("id"), "COMPLETED")
	large := M{"toAccountId": c.Savings, "amount": "40.00", "currency": "AUD", "agentRunId": run}
	t.Do(c.Session, "transactions.createAgentPayment", Call{Path: path, Headers: M{"Idempotency-Key": client.UUID()}, Body: large, Want: []int{http.StatusPreconditionRequired}})
	confirmation := t.Do(c.Session, "transactions.createMandateConfirmation", Call{Path: path, Body: M{"toAccountId": c.Savings, "amount": "40.00", "agentRunId": run}})
	large["confirmationToken"] = confirmation.Ref("confirmationToken")
	t.Do(c.Session, "transactions.createAgentPayment", Call{Path: path, Headers: M{"Idempotency-Key": client.UUID()}, Body: large})
	t.Equal("mandate uses", t.Do(c.Session, "transactions.getMandate", Call{Path: path}).Get("usedCount"), 2)
	t.Equal("mandate", t.Do(c.Session, "transactions.revokeMandate", Call{Path: path, Body: M{}}).Get("status"), "REVOKED")
}

const (
	basics   = "bank:accounts.basic:read"
	balances = "bank:accounts.balances:read"
	history  = "bank:transactions:read"
)

// dataSharing is consumer data right sharing end to end: an operator registers a recipient, the
// customer consents, the recipient reads with its own token, and loses access on revocation.
func dataSharing(t *T) {
	t.Need(client.Gateway, client.OpenBanking)
	c := t.Customer()
	recipient := t.Do(t.Operator(), "openbanking.registerRecipient", Call{Body: M{"name": "Simulated Budget App"}})
	t.Do(c.Session, "openbanking.listRecipients", Call{})
	consent := t.Do(c.Session, "openbanking.createConsent", Call{Body: M{"recipientClientId": recipient.Ref("clientId"),
		"scopes": []any{basics, balances, history}, "accountIds": []any{c.Everyday}, "sharingDuration": 86400}})
	path := M{"id": consent.Ref("id")}
	t.Do(c.Session, "openbanking.amendConsent", Call{Path: path, Body: M{"accountIds": []any{c.Everyday, c.Savings}}})
	t.Do(c.Session, "openbanking.listConsents", Call{})
	t.Do(c.Session, "transactions.deposit", Call{Body: M{"accountId": c.Everyday, "amount": 15, "description": "Shared deposit"}})

	app := t.env.Client.Session("recipient")
	token := t.Do(app, "openbanking.issueToken", Call{Encoding: client.Form, Body: M{"grant_type": "client_credentials", "consent_id": consent.Ref("id"),
		"client_id": recipient.Ref("clientId"), "client_secret": recipient.Ref("clientSecret")}})
	headers := M{"Authorization": client.Sprintf("Bearer %s", token.Ref("access_token")), "x-v": 1}
	shared := t.Do(app, "openbanking.listBankingAccounts", Call{Headers: headers})
	t.Equal("shared accounts", len(shared.List("data.accounts")), 2)
	t.Do(app, "openbanking.listBankingBalances", Call{Headers: headers})
	at := slices.IndexFunc(shared.List("data.accounts"), func(account any) bool { return account.(M)["accountId"] == c.Everyday.String() })
	t.Check(at >= 0, "the everyday account is not shared")
	account := M{"accountId": shared.Ref(fmt.Sprintf("data.accounts.%d.accountId", at))}
	t.Do(app, "openbanking.getBankingAccountBalance", Call{Path: account, Headers: headers})
	listed := t.Poll(app, "openbanking.listBankingTransactions", Call{Path: account, Headers: headers}, "data.transactions")
	t.Do(app, "openbanking.getBankingTransaction", Call{Path: M{"accountId": account["accountId"], "transactionId": listed.Ref("data.transactions.0.transactionId")}, Headers: headers})
	t.Check(len(t.Do(c.Session, "openbanking.listDataAccess", Call{Path: path}).JSON.(M)) > 0, "the customer cannot see who read their data")
	t.Do(c.Session, "openbanking.revokeConsent", Call{Path: path, Body: M{}})
	t.Do(app, "openbanking.listBankingAccounts", Call{Headers: headers, Want: []int{401, 403}})
}
