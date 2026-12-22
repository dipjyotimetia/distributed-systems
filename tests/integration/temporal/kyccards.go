package integration

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"time"

	"go.temporal.io/sdk/workflow"
	"microsvc/integration/temporal/openapi/accounts"
)

const (
	cardsAccountBalance = 100
	cardsAuthorization  = "10.00"
	cardsChargeKey      = "kyc-cards-charge"
	// cardsOverLimit is above fraud-service's per-transaction amount rule (USD 1000), so the
	// authorization is declined by fraud screening before any ledger movement.
	cardsOverLimit    = "1200.00"
	cardsLimitDecline = "Amount exceeds limit"
	// cardsApprovalReason is fraud-service's reason for an approved transaction, which
	// cards-service keeps on an approved authorization.
	cardsApprovalReason = "OK"
	kycReviewLimit      = 45 * time.Second
	// kycDocument has the shape of an identity document number, so the screener approves it alone.
	kycDocument = "AU1234567"
	// kycFourEyesReference is in KYC_FOUR_EYES_REFERENCES (stack/kyc.compose.yml).
	kycFourEyesReference = "PEP-REVIEW"
)

// kycPendingHold is how many seconds a REVIEW case must be seen waiting.
var kycPendingHold = 5

// The frontend routes call kyc-service and cards-service over gRPC and map only
// Unauthenticated, PermissionDenied and InvalidArgument to their own HTTP
// status. Every other gRPC code, including FailedPrecondition and
// Unavailable, becomes 502, so those are identified by the service's message.
const (
	messageNeedsKYC     = "kyc approval is required"
	messageNotOwned     = "account is not owned"
	messageNotOperator  = "operations access is required"
	messageNotPending   = "case is not waiting for review"
	messageKeyReused    = "idempotency key was reused"
	messageInvalidInput = "amount, merchant, and idempotency key are required"
	messageSignIn       = "sign in to continue"
	messageSameOperator = "a different operator must approve this decision"
)

type kycCase struct {
	ID                string `json:"id"`
	CustomerID        string `json:"customerId"`
	FullName          string `json:"fullName"`
	DocumentReference string `json:"documentReference"`
	Status            string `json:"status"`
}

type kycStatus struct {
	Status string   `json:"status"`
	Latest *kycCase `json:"latest"`
}

type kycQueue struct {
	Cases []kycCase `json:"cases"`
}

type cardRecord struct {
	Token     string `json:"token"`
	AccountID string `json:"accountId"`
	LastFour  string `json:"lastFour"`
}

type cardList struct {
	Cards []cardRecord `json:"cards"`
}

type cardAuthorization struct {
	ID        string `json:"id"`
	CardToken string `json:"cardToken"`
	Approved  bool   `json:"approved"`
	Reason    string `json:"reason"`
	Amount    string `json:"amount"`
	Merchant  string `json:"merchant"`
}

// KYCCardsJourney covers the KYC Review workflow through the frontend KYC and
// cards routes: card issuing is gated on KYC, a human decision completes a
// REVIEW case, the screener decides REJECT references, and card authorizations
// are idempotent. It then stops the KYC worker while an application arrives, and
// takes a high-risk case through two operators. The operators must be the first two
// registered users: the scenario's Compose overlay sets KYC_OPERATOR_IDS to IDs 1 and
// 2 in a database without seeded users.
func KYCCardsJourney(ctx workflow.Context, input Input) ([]BoundaryEvidence, error) {
	var a *Activities
	writes := workflow.WithActivityOptions(ctx, mutationOptions())
	reads := workflow.WithActivityOptions(ctx, evidenceOptions())
	polls := workflow.WithActivityOptions(ctx, pollOptions(kycReviewLimit))
	operator := Input{User: input.User + "op"}
	secondOperator := Input{User: input.User + "op2"}
	rejected := Input{User: input.User + "b"}
	queued := Input{User: input.User + "c"}
	var userID, rejectedID, queuedID, accountID, otherAccountID int64
	// The operators register first so that they receive the IDs in KYC_OPERATOR_IDS.
	if err := workflow.ExecuteActivity(writes, a.Register, operator).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.Register, secondOperator).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.Register, input).Get(ctx, &userID); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.Register, rejected).Get(ctx, &rejectedID); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.Register, queued).Get(ctx, &queuedID); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(workflow.WithActivityOptions(ctx, pollOptions(90*time.Second)), a.AwaitKYCServices, input, 90).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertKYCOperator, operator, input).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.CreateAccount, input, "CHECKING", cardsAccountBalance).Get(ctx, &accountID); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.CreateAccount, rejected, "CHECKING", 10).Get(ctx, &otherAccountID); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.AssertCardRequiresKYC, input, accountID, "NONE").Get(ctx, nil); err != nil {
		return nil, err
	}

	var review kycCase
	if err := workflow.ExecuteActivity(writes, a.ApplyKYC, input, userID, "REVIEW").Get(ctx, &review); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertKYCPending, input, operator, review, accountID).Get(ctx, nil); err != nil {
		return nil, err
	}
	var approved kycCase
	if err := workflow.ExecuteActivity(writes, a.DecideKYC, operator, review, true).Get(ctx, &approved); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(polls, a.AwaitKYCStatus, input, "APPROVED", int(kycReviewLimit.Seconds())).Get(ctx, nil); err != nil {
		return nil, err
	}

	var card cardRecord
	if err := workflow.ExecuteActivity(writes, a.IssueCard, input, accountID).Get(ctx, &card); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.AssertCardOnForeignAccount, input, otherAccountID).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.VerifyCardList, input, rejected, card).Get(ctx, nil); err != nil {
		return nil, err
	}
	var charge cardAuthorization
	if err := workflow.ExecuteActivity(writes, a.AuthorizeCard, input, card, cardsChargeKey, cardsAuthorization, "COFFEE", true, cardsApprovalReason).Get(ctx, &charge); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.AssertAccountBalance, input, accountID, cardsAccountBalance-10).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertAuthorizationReplay, input, card, cardsChargeKey, charge).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AuthorizeCard, input, card, "kyc-cards-decline", cardsOverLimit, "COFFEE", false, cardsLimitDecline).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.AssertAccountBalance, input, accountID, cardsAccountBalance-10).Get(ctx, nil); err != nil {
		return nil, err
	}

	// The same USD 90 after the replay and the decline shows neither moved funds.
	var refused kycCase
	if err := workflow.ExecuteActivity(writes, a.ApplyKYC, rejected, rejectedID, "REJECT").Get(ctx, &refused); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(polls, a.AwaitKYCStatus, rejected, "REJECTED", int(kycReviewLimit.Seconds())).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(reads, a.AssertCardRequiresKYC, rejected, otherAccountID, "REJECTED").Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertDecideConflict, operator, []kycCase{approved, refused}).Get(ctx, nil); err != nil {
		return nil, err
	}

	// An application that arrives while the worker is down waits, and is decided without an operator afterwards.
	if err := workflow.ExecuteActivity(writes, a.ControlKYCWorker, "stop").Get(ctx, nil); err != nil {
		return nil, err
	}
	var waiting kycCase
	if err := workflow.ExecuteActivity(writes, a.ApplyKYC, queued, queuedID, kycDocument).Get(ctx, &waiting); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertKYCWaiting, queued, operator, waiting).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.ControlKYCWorker, "start").Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(polls, a.AwaitKYCStatus, queued, "APPROVED", int(kycReviewLimit.Seconds())).Get(ctx, nil); err != nil {
		return nil, err
	}

	// The rejected customer applies again with a reference that needs two operators.
	var highRisk kycCase
	if err := workflow.ExecuteActivity(writes, a.ApplyKYC, rejected, rejectedID, kycFourEyesReference).Get(ctx, &highRisk); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.AssertKYCNeedsSecondOperator, rejected, operator, highRisk).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(writes, a.DecideKYC, secondOperator, highRisk, true).Get(ctx, nil); err != nil {
		return nil, err
	}
	if err := workflow.ExecuteActivity(polls, a.AwaitKYCStatus, rejected, "APPROVED", int(kycReviewLimit.Seconds())).Get(ctx, nil); err != nil {
		return nil, err
	}
	return []BoundaryEvidence{{
		Boundary: "KYC review",
		Expected: "a REVIEW case stays pending until an operator approves it, a REJECT reference ends REJECTED, and a decided case cannot be decided again",
		Observed: "operator and customer roles were enforced; the pending case reached APPROVED after Decide; the REJECT case reached REJECTED; Decide on both returned FailedPrecondition",
	}, {
		Boundary: "KYC worker outage",
		Expected: "an application made while the worker is stopped stays pending, then is approved without an operator",
		Observed: "the case stayed PENDING and out of the operator queue while the worker was stopped, and reached APPROVED after it started",
	}, {
		Boundary: "KYC second operator",
		Expected: "one operator cannot approve a high-risk case alone",
		Observed: "the first approval left the customer PENDING, the same operator was refused, and the second operator's approval reached APPROVED",
	}, {
		Boundary: "Cards",
		Expected: "no card before KYC approval, an owned account, one approved USD 10 authorization and one fraud decline over the amount limit",
		Observed: "IssueCard returned PermissionDenied until approval and for a foreign account; the card was listed; the key replay returned the same authorization and a conflicting reuse returned FailedPrecondition; the balance stayed USD 90",
	}}, nil
}

func grpcMessage(res HTTPResponse) string {
	var body struct{ Message string }
	_ = json.Unmarshal(res.Body, &body)
	return body.Message
}

// rejectedCall checks a frontend gRPC route refused the request with the
// HTTP status and service message that its gRPC code maps to.
func rejectedCall(action string, res HTTPResponse, status int, message string) error {
	if res.Status != status || grpcMessage(res) != message {
		return fmt.Errorf("%s returned %d %q, expected %d %q", action, res.Status, grpcMessage(res), status, message)
	}
	return nil
}

func acceptedCall(action string, res HTTPResponse, dst any) error {
	if res.Status != http.StatusOK {
		return fmt.Errorf("%s returned %d %q, expected 200", action, res.Status, grpcMessage(res))
	}
	if err := json.Unmarshal(res.Body, dst); err != nil {
		return fmt.Errorf("decode %s response", action)
	}
	return nil
}

func (a *Activities) kycStatus(ctx context.Context, token string) (kycStatus, error) {
	res, err := request(ctx, http.MethodGet, a.Frontend, "/api/v1/kyc", token, nil)
	if err != nil {
		return kycStatus{}, err
	}
	var status kycStatus
	return status, acceptedCall("GET /api/v1/kyc", res, &status)
}

func (a *Activities) kycQueue(ctx context.Context, token string) (HTTPResponse, error) {
	return request(ctx, http.MethodGet, a.Frontend, "/api/v1/operations/kyc", token, nil)
}

func (a *Activities) issueCard(ctx context.Context, token string, accountID int64) (HTTPResponse, error) {
	return request(ctx, http.MethodPost, a.Frontend, "/api/v1/cards", token, map[string]int64{"accountId": accountID})
}

// AwaitKYCServices waits for the frontend to reach both gRPC services, which
// have no readiness check in Compose. A new customer has no KYC case or cards.
func (a *Activities) AwaitKYCServices(ctx context.Context, input Input, limitSeconds int) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	return pollUntil(ctx, time.Duration(limitSeconds)*time.Second, time.Second, func(ctx context.Context) (bool, error) {
		status, err := a.kycStatus(ctx, token)
		if err != nil {
			return false, err
		}
		if status.Status != "NONE" || status.Latest != nil {
			return false, permanent(fmt.Errorf("a new customer must have no KYC case"))
		}
		res, err := request(ctx, http.MethodGet, a.Frontend, "/api/v1/cards", token, nil)
		if err != nil {
			return false, err
		}
		var cards cardList
		if err := acceptedCall("GET /api/v1/cards", res, &cards); err != nil {
			return false, err
		}
		return len(cards.Cards) == 0, nil
	})
}

// AssertKYCOperator checks the operator allow-list: the first registered user is
// an operator and a customer is not. It also rejects anonymous callers.
func (a *Activities) AssertKYCOperator(ctx context.Context, operator, customer Input) error {
	opToken, err := a.login(ctx, operator)
	if err != nil {
		return err
	}
	queue, err := a.kycQueue(ctx, opToken)
	if err != nil {
		return err
	}
	var cases kycQueue
	if err := acceptedCall("GET /api/v1/operations/kyc as operator (register the operator first; KYC_OPERATOR_IDS must name it)", queue, &cases); err != nil {
		return err
	}
	token, err := a.login(ctx, customer)
	if err != nil {
		return err
	}
	denied, err := a.kycQueue(ctx, token)
	if err != nil {
		return err
	}
	if err := rejectedCall("GET /api/v1/operations/kyc as customer", denied, http.StatusForbidden, messageNotOperator); err != nil {
		return err
	}
	decide, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/operations/kyc", token, map[string]any{"caseId": "00000000-0000-0000-0000-000000000000", "approve": true})
	if err != nil {
		return err
	}
	if err := rejectedCall("POST /api/v1/operations/kyc as customer", decide, http.StatusForbidden, messageNotOperator); err != nil {
		return err
	}
	anonymous, err := request(ctx, http.MethodGet, a.Frontend, "/api/v1/kyc", "", nil)
	if err != nil {
		return err
	}
	return rejectedCall("GET /api/v1/kyc without a token", anonymous, http.StatusUnauthorized, messageSignIn)
}

// AssertCardRequiresKYC checks the customer's KYC status and that IssueCard is
// refused with PermissionDenied while it is anything but APPROVED.
func (a *Activities) AssertCardRequiresKYC(ctx context.Context, input Input, accountID int64, wantStatus string) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	status, err := a.kycStatus(ctx, token)
	if err != nil {
		return err
	}
	if status.Status != wantStatus {
		return fmt.Errorf("KYC status is %s, expected %s", status.Status, wantStatus)
	}
	res, err := a.issueCard(ctx, token, accountID)
	if err != nil {
		return err
	}
	return rejectedCall("POST /api/v1/cards without approved KYC", res, http.StatusForbidden, messageNeedsKYC)
}

// ApplyKYC submits an application whose document reference selects the fixture screener outcome.
func (a *Activities) ApplyKYC(ctx context.Context, input Input, userID int64, reference string) (kycCase, error) {
	token, err := a.login(ctx, input)
	if err != nil {
		return kycCase{}, err
	}
	res, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/kyc", token, map[string]string{"fullName": "Integration Customer", "documentReference": reference})
	if err != nil {
		return kycCase{}, err
	}
	var item kycCase
	if err := acceptedCall("POST /api/v1/kyc", res, &item); err != nil {
		return kycCase{}, err
	}
	if item.ID == "" || item.CustomerID != strconv.FormatInt(userID, 10) || item.DocumentReference != reference || item.Status != "PENDING" {
		return kycCase{}, fmt.Errorf("new KYC application must be PENDING for the applicant")
	}
	return item, nil
}

// AssertKYCPending checks that a REVIEW case waits for a human: it stays PENDING,
// it is in the operator queue, re-applying returns the same case, the customer
// cannot decide it, and a card still cannot be issued.
func (a *Activities) AssertKYCPending(ctx context.Context, input, operator Input, item kycCase, accountID int64) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	opToken, err := a.login(ctx, operator)
	if err != nil {
		return err
	}
	if err := a.holdKYCPending(ctx, token, item, "until an operator decides"); err != nil {
		return err
	}
	queue, err := a.kycQueue(ctx, opToken)
	if err != nil {
		return err
	}
	var cases kycQueue
	if err := acceptedCall("GET /api/v1/operations/kyc", queue, &cases); err != nil {
		return err
	}
	if len(cases.Cases) != 1 || cases.Cases[0].ID != item.ID {
		return fmt.Errorf("operator queue must hold exactly the pending REVIEW case")
	}
	again, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/kyc", token, map[string]string{"fullName": "Integration Customer", "documentReference": "REVIEW"})
	if err != nil {
		return err
	}
	var repeated kycCase
	if err := acceptedCall("POST /api/v1/kyc again", again, &repeated); err != nil {
		return err
	}
	if repeated.ID != item.ID {
		return fmt.Errorf("re-applying while pending must return the same case")
	}
	own, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/operations/kyc", token, map[string]any{"caseId": item.ID, "approve": true})
	if err != nil {
		return err
	}
	if err := rejectedCall("POST /api/v1/operations/kyc by the applicant", own, http.StatusForbidden, messageNotOperator); err != nil {
		return err
	}
	return a.AssertCardRequiresKYC(ctx, input, accountID, "PENDING")
}

// ControlKYCWorker stops, starts or restarts the KYC worker container.
func (a *Activities) ControlKYCWorker(ctx context.Context, action string) error {
	return controlContainer(ctx, "KYC worker", a.KYCWorkerContainer, action)
}

// holdKYCPending checks for kycPendingHold seconds that the customer sees the case as PENDING.
func (a *Activities) holdKYCPending(ctx context.Context, token string, item kycCase, reason string) error {
	for range kycPendingHold {
		status, err := a.kycStatus(ctx, token)
		if err != nil {
			return err
		}
		if status.Status != "PENDING" || status.Latest == nil || status.Latest.ID != item.ID {
			return fmt.Errorf("KYC status is %s, expected PENDING %s", status.Status, reason)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(time.Second):
		}
	}
	return nil
}

// AssertKYCWaiting checks that a case the screener can decide alone waits for the stopped
// worker, and is not offered to an operator meanwhile.
func (a *Activities) AssertKYCWaiting(ctx context.Context, input, operator Input, item kycCase) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	if err := a.holdKYCPending(ctx, token, item, "while the worker is stopped"); err != nil {
		return err
	}
	opToken, err := a.login(ctx, operator)
	if err != nil {
		return err
	}
	res, err := a.kycQueue(ctx, opToken)
	if err != nil {
		return err
	}
	var queue kycQueue
	if err := acceptedCall("GET /api/v1/operations/kyc", res, &queue); err != nil {
		return err
	}
	for _, waiting := range queue.Cases {
		if waiting.ID == item.ID {
			return fmt.Errorf("a case for the screener must not be in the operator queue")
		}
	}
	return nil
}

// AssertKYCNeedsSecondOperator records the first operator's approval of a high-risk case and
// checks that it decides nothing yet: the same operator cannot confirm it and the customer
// still sees PENDING.
func (a *Activities) AssertKYCNeedsSecondOperator(ctx context.Context, input, operator Input, item kycCase) error {
	opToken, err := a.login(ctx, operator)
	if err != nil {
		return err
	}
	approve := map[string]any{"caseId": item.ID, "approve": true}
	res, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/operations/kyc", opToken, approve)
	if err != nil {
		return err
	}
	var proposed kycCase
	if err := acceptedCall("POST /api/v1/operations/kyc for a high-risk case", res, &proposed); err != nil {
		return err
	}
	if proposed.ID != item.ID || proposed.Status != "PENDING_APPROVAL" {
		return fmt.Errorf("the first approval moved the case to %s, expected PENDING_APPROVAL (KYC_FOUR_EYES_REFERENCES must name %s)", proposed.Status, item.DocumentReference)
	}
	res, err = request(ctx, http.MethodPost, a.Frontend, "/api/v1/operations/kyc", opToken, approve)
	if err != nil {
		return err
	}
	if err := rejectedCall("POST /api/v1/operations/kyc by the same operator", res, http.StatusForbidden, messageSameOperator); err != nil {
		return err
	}
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	return a.holdKYCPending(ctx, token, item, "until a second operator approves")
}

// DecideKYC records an operator decision on a case.
func (a *Activities) DecideKYC(ctx context.Context, operator Input, item kycCase, approve bool) (kycCase, error) {
	token, err := a.login(ctx, operator)
	if err != nil {
		return kycCase{}, err
	}
	res, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/operations/kyc", token, map[string]any{"caseId": item.ID, "approve": approve})
	if err != nil {
		return kycCase{}, err
	}
	want := "REJECTED"
	if approve {
		want = "APPROVED"
	}
	var decided kycCase
	if err := acceptedCall("POST /api/v1/operations/kyc", res, &decided); err != nil {
		return kycCase{}, err
	}
	if decided.ID != item.ID || decided.Status != want {
		return kycCase{}, fmt.Errorf("decision did not move the case to %s", want)
	}
	return decided, nil
}

// AwaitKYCStatus polls the customer's status until it reaches the wanted value.
func (a *Activities) AwaitKYCStatus(ctx context.Context, input Input, want string, limitSeconds int) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	return pollUntil(ctx, time.Duration(limitSeconds)*time.Second, time.Second, func(ctx context.Context) (bool, error) {
		status, err := a.kycStatus(ctx, token)
		if err != nil {
			return false, err
		}
		if status.Status != want {
			return false, fmt.Errorf("KYC status is %s", status.Status)
		}
		return true, nil
	})
}

var lastFour = regexp.MustCompile(`^[0-9]{4}$`)

// IssueCard issues a card on an owned account after KYC approval.
func (a *Activities) IssueCard(ctx context.Context, input Input, accountID int64) (cardRecord, error) {
	token, err := a.login(ctx, input)
	if err != nil {
		return cardRecord{}, err
	}
	res, err := a.issueCard(ctx, token, accountID)
	if err != nil {
		return cardRecord{}, err
	}
	var card cardRecord
	if err := acceptedCall("POST /api/v1/cards", res, &card); err != nil {
		return cardRecord{}, err
	}
	if card.Token == "" || card.AccountID != strconv.FormatInt(accountID, 10) || !lastFour.MatchString(card.LastFour) {
		return cardRecord{}, fmt.Errorf("issued card did not match the account")
	}
	return card, nil
}

// AssertCardOnForeignAccount checks that KYC approval does not allow a card on another customer's account.
func (a *Activities) AssertCardOnForeignAccount(ctx context.Context, input Input, foreignAccountID int64) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	res, err := a.issueCard(ctx, token, foreignAccountID)
	if err != nil {
		return err
	}
	return rejectedCall("POST /api/v1/cards for a foreign account", res, http.StatusForbidden, messageNotOwned)
}

// VerifyCardList checks the owner lists exactly the issued card and another customer lists none.
func (a *Activities) VerifyCardList(ctx context.Context, input, other Input, card cardRecord) error {
	for _, who := range []struct {
		input Input
		want  []cardRecord
	}{{input, []cardRecord{card}}, {other, nil}} {
		token, err := a.login(ctx, who.input)
		if err != nil {
			return err
		}
		res, err := request(ctx, http.MethodGet, a.Frontend, "/api/v1/cards", token, nil)
		if err != nil {
			return err
		}
		var cards cardList
		if err := acceptedCall("GET /api/v1/cards", res, &cards); err != nil {
			return err
		}
		if len(cards.Cards) != len(who.want) || (len(who.want) == 1 && cards.Cards[0] != who.want[0]) {
			return fmt.Errorf("card list did not match the issued cards")
		}
	}
	return nil
}

func (a *Activities) authorize(ctx context.Context, token string, card cardRecord, key, amount, merchant string) (HTTPResponse, error) {
	return request(ctx, http.MethodPost, a.Frontend, "/api/v1/cards/authorize", token, map[string]string{
		"cardToken": card.Token, "idempotencyKey": key, "amount": amount, "merchant": merchant,
	})
}

// AuthorizeCard authorizes a purchase and checks the expected decision. Declines come from
// fraud screening (for example an amount over its limit) before any ledger movement, or from
// the ledger when funds are insufficient.
func (a *Activities) AuthorizeCard(ctx context.Context, input Input, card cardRecord, key, amount, merchant string, approved bool, reason string) (cardAuthorization, error) {
	token, err := a.login(ctx, input)
	if err != nil {
		return cardAuthorization{}, err
	}
	res, err := a.authorize(ctx, token, card, key, amount, merchant)
	if err != nil {
		return cardAuthorization{}, err
	}
	var result cardAuthorization
	if err := acceptedCall("POST /api/v1/cards/authorize", res, &result); err != nil {
		return cardAuthorization{}, err
	}
	if result.ID == "" || result.CardToken != card.Token || result.Approved != approved || result.Reason != reason ||
		result.Amount != amount || result.Merchant != merchant {
		return cardAuthorization{}, fmt.Errorf("authorization for %s did not match the expected decision", merchant)
	}
	return result, nil
}

// AssertAuthorizationReplay checks the idempotency key: repeating the request
// returns the stored authorization, reusing the key for a different amount or
// merchant is FailedPrecondition, and a missing key is InvalidArgument.
func (a *Activities) AssertAuthorizationReplay(ctx context.Context, input Input, card cardRecord, key string, prior cardAuthorization) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	res, err := a.authorize(ctx, token, card, key, prior.Amount, prior.Merchant)
	if err != nil {
		return err
	}
	var replay cardAuthorization
	if err := acceptedCall("POST /api/v1/cards/authorize replay", res, &replay); err != nil {
		return err
	}
	if replay != prior {
		return fmt.Errorf("replaying the idempotency key must return the stored authorization")
	}
	for _, change := range []struct{ amount, merchant string }{{"11.00", prior.Merchant}, {prior.Amount, "TEA"}} {
		res, err := a.authorize(ctx, token, card, key, change.amount, change.merchant)
		if err != nil {
			return err
		}
		if err := rejectedCall("POST /api/v1/cards/authorize with a reused key", res, http.StatusConflict, messageKeyReused); err != nil {
			return err
		}
	}
	res, err = a.authorize(ctx, token, card, "", prior.Amount, prior.Merchant)
	if err != nil {
		return err
	}
	if err := rejectedCall("POST /api/v1/cards/authorize without a key", res, http.StatusBadRequest, messageInvalidInput); err != nil {
		return err
	}
	return nil
}

// AssertAccountBalance checks the posted balance of an owned account.
func (a *Activities) AssertAccountBalance(ctx context.Context, input Input, accountID int64, want int) error {
	token, err := a.login(ctx, input)
	if err != nil {
		return err
	}
	client, err := a.accountsAPI()
	if err != nil {
		return err
	}
	result, err := client.GetAccountBalanceWithResponse(ctx, accountID, accounts.RequestEditorFn(bearer(token)))
	if err != nil {
		return fmt.Errorf("GET /api/v1/accounts/%d/balance request failed", accountID)
	}
	if result.StatusCode() != http.StatusOK || result.JSON200 == nil {
		return unexpectedStatus(http.MethodGet, fmt.Sprintf("/api/v1/accounts/%d/balance", accountID), result.StatusCode(), http.StatusOK)
	}
	if amountValue(result.JSON200.Balance) != float64(want) {
		return fmt.Errorf("account %d expected balance %d", accountID, want)
	}
	return nil
}

// AssertDecideConflict checks that Decide on a case that is no longer pending
// is FailedPrecondition whichever way the operator decides.
func (a *Activities) AssertDecideConflict(ctx context.Context, operator Input, cases []kycCase) error {
	token, err := a.login(ctx, operator)
	if err != nil {
		return err
	}
	for _, item := range cases {
		for _, approve := range []bool{true, false} {
			res, err := request(ctx, http.MethodPost, a.Frontend, "/api/v1/operations/kyc", token, map[string]any{"caseId": item.ID, "approve": approve})
			if err != nil {
				return err
			}
			if err := rejectedCall("POST /api/v1/operations/kyc on a decided case", res, http.StatusConflict, messageNotPending); err != nil {
				return err
			}
		}
	}
	return nil
}
