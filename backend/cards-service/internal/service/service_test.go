package service

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	cardsv1 "github.com/dipjyotimetia/distributed-systems/backend/cards-service/gen/cards/v1"
	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
	kycv1 "github.com/dipjyotimetia/distributed-systems/backend/kyc-service/gen/kyc/v1"
	"github.com/golang-jwt/jwt/v5"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

// memory is an in-memory Repository with the same claim/lease semantics as the Postgres store.
type memory struct {
	mu     sync.Mutex
	cards  map[string]Card
	auths  map[string]Authorization
	leases map[string]time.Time
	owner  map[string]int64
	now    func() time.Time
}

func newMemory() *memory {
	return &memory{cards: map[string]Card{}, auths: map[string]Authorization{}, leases: map[string]time.Time{}, owner: map[string]int64{}, now: time.Now}
}

func (m *memory) InsertCard(_ context.Context, customer int64, card Card) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.cards[card.Token] = card
	m.owner[card.Token] = customer
	return nil
}
func (m *memory) ListCards(_ context.Context, customer int64) ([]Card, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	cards := make([]Card, 0)
	for token, owner := range m.owner {
		if owner == customer {
			cards = append(cards, m.cards[token])
		}
	}
	return cards, nil
}
func (m *memory) FindCard(_ context.Context, customer int64, token string) (Card, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.owner[token] != customer {
		return Card{}, status.Error(codes.NotFound, "missing")
	}
	return m.cards[token], nil
}
func (m *memory) SetCardStatus(_ context.Context, customer int64, token, next string) (Card, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.owner[token] != customer {
		// The Postgres store's UPDATE ... RETURNING finds no row.
		return Card{}, sql.ErrNoRows
	}
	card := m.cards[token]
	card.Status = next
	m.cards[token] = card
	return card, nil
}
func (m *memory) FindAuthorization(_ context.Context, token, key string) (Authorization, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	item, ok := m.auths[token+"/"+key]
	return item, ok, nil
}
func (m *memory) ClaimAuthorization(_ context.Context, item Authorization, lease time.Duration) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	id := item.CardToken + "/" + item.Key
	if _, ok := m.auths[id]; ok {
		return false, nil
	}
	m.auths[id] = item
	m.leases[id] = m.now().Add(lease)
	return true, nil
}
func (m *memory) AcquireAuthorization(_ context.Context, token, key string, lease time.Duration) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	id := token + "/" + key
	item, ok := m.auths[id]
	if !ok || item.State == StateFinal || m.leases[id].After(m.now()) {
		return false, nil
	}
	m.leases[id] = m.now().Add(lease)
	return true, nil
}
func (m *memory) UpdateAuthorization(_ context.Context, item Authorization, release bool) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	id := item.CardToken + "/" + item.Key
	if existing, ok := m.auths[id]; !ok || existing.State == StateFinal {
		return nil
	}
	m.auths[id] = item
	if release {
		m.leases[id] = m.now()
	}
	return nil
}

func (m *memory) only(t *testing.T) Authorization {
	t.Helper()
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.auths) != 1 {
		t.Fatalf("authorizations: %v", m.auths)
	}
	for _, item := range m.auths {
		return item
	}
	return Authorization{}
}

type fakeKyc struct{ status string }

func (f fakeKyc) Apply(context.Context, *kycv1.ApplyRequest, ...grpc.CallOption) (*kycv1.Case, error) {
	return nil, nil
}
func (f fakeKyc) GetStatus(context.Context, *kycv1.GetStatusRequest, ...grpc.CallOption) (*kycv1.Status, error) {
	return &kycv1.Status{Status: f.status}, nil
}
func (f fakeKyc) Queue(context.Context, *kycv1.QueueRequest, ...grpc.CallOption) (*kycv1.QueueResponse, error) {
	return &kycv1.QueueResponse{}, nil
}
func (f fakeKyc) Decide(context.Context, *kycv1.DecideRequest, ...grpc.CallOption) (*kycv1.Case, error) {
	return nil, nil
}

type fakeLedger struct{}

func (fakeLedger) Owns(context.Context, string, int64) error { return nil }
func (fakeLedger) Withdraw(context.Context, int64, int64, string, string, string) error {
	return nil
}

// recordingLedger models the ledger's per-operation idempotency: an operation moves money once,
// however many times it is replayed. errs are returned (in order) before the movement is applied.
type recordingLedger struct {
	mu         sync.Mutex
	calls      []string
	moved      map[string]string
	errs       []error
	afterApply []error
	hold       chan struct{}
}

func (*recordingLedger) Owns(context.Context, string, int64) error { return nil }
func (l *recordingLedger) Withdraw(_ context.Context, _, _ int64, amount, operation, _ string) error {
	if l.hold != nil {
		<-l.hold
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	l.calls = append(l.calls, operation)
	if len(l.errs) > 0 {
		err := l.errs[0]
		l.errs = l.errs[1:]
		return err
	}
	if l.moved == nil {
		l.moved = map[string]string{}
	}
	l.moved[operation] = amount
	if len(l.afterApply) > 0 {
		// The movement was applied but the answer was lost (e.g. COMMIT deadline exceeded).
		err := l.afterApply[0]
		l.afterApply = l.afterApply[1:]
		return err
	}
	return nil
}

type fakeFraud struct {
	approved bool
	reason   string
	err      error
	mu       *sync.Mutex
	seen     *[]*fraudv1.TransactionRequest
}

func (f fakeFraud) CheckTransaction(_ context.Context, request *fraudv1.TransactionRequest, _ ...grpc.CallOption) (*fraudv1.FraudCheckResponse, error) {
	if f.seen != nil {
		f.mu.Lock()
		*f.seen = append(*f.seen, request)
		f.mu.Unlock()
	}
	if f.err != nil {
		return nil, f.err
	}
	reason := f.reason
	if reason == "" {
		reason = "rule"
	}
	return &fraudv1.FraudCheckResponse{Approved: f.approved, Reason: reason}, nil
}

func signedIn(t *testing.T) context.Context {
	return metadata.NewIncomingContext(context.Background(), metadata.Pairs("authorization", "Bearer "+token(t)))
}

func issue(t *testing.T, server *Server) *cardsv1.Card {
	t.Helper()
	card, err := server.IssueCard(signedIn(t), &cardsv1.IssueCardRequest{AccountId: 4})
	if err != nil {
		t.Fatal(err)
	}
	return card
}

func TestIssueRequiresKycAndAuthorizeIsIdempotent(t *testing.T) {
	server := &Server{
		Repo:   newMemory(),
		Secret: []byte("secret"),
		Ledger: fakeLedger{},
		Kyc:    fakeKyc{status: "PENDING"}, Fraud: fakeFraud{approved: true},
	}
	ctx := signedIn(t)
	if _, err := server.IssueCard(ctx, &cardsv1.IssueCardRequest{AccountId: 4}); status.Code(err) != codes.PermissionDenied {
		t.Fatal(err)
	}
	server.Kyc = fakeKyc{status: "APPROVED"}
	card := issue(t, server)
	issued, err := time.Parse(time.RFC3339, card.GetIssuedAt())
	if err != nil || time.Since(issued) > time.Minute {
		t.Fatalf("issued_at %q: %v", card.GetIssuedAt(), err)
	}
	listed, err := server.ListCards(ctx, &cardsv1.ListCardsRequest{})
	if err != nil || len(listed.GetCards()) != 1 || listed.GetCards()[0].GetIssuedAt() != card.GetIssuedAt() {
		t.Fatalf("list %+v %v", listed, err)
	}
	first, err := server.Authorize(ctx, &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "retry", Amount: "10.50", Merchant: "Cafe"})
	if err != nil || !first.Approved || first.Reason != "rule" {
		t.Fatal(err, first)
	}
	if first.Id != OperationID(card.Token, "retry") {
		t.Fatalf("authorization id %s is not the ledger operation id", first.Id)
	}
	second, err := server.Authorize(ctx, &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "retry", Amount: "10.50", Merchant: "Cafe"})
	if err != nil || second.Id != first.Id {
		t.Fatal(err, second)
	}
	if _, err := server.Authorize(ctx, &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "retry", Amount: "11.00", Merchant: "Cafe"}); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("reused key with another amount: %v", err)
	}
}

func TestFraudDeclineIsRecordedWithoutTouchingTheLedger(t *testing.T) {
	ledger := &recordingLedger{}
	server := &Server{Repo: newMemory(), Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger,
		Fraud: fakeFraud{approved: false, reason: "Amount exceeds limit"}}
	card := issue(t, server)
	declined, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "other", Amount: "3.00", Merchant: "Cafe"})
	if err != nil || declined.Approved || declined.Reason != "Amount exceeds limit" {
		t.Fatal(err, declined)
	}
	if len(ledger.calls) != 0 {
		t.Fatalf("ledger called %v", ledger.calls)
	}
}

func TestFraudScreeningGetsCardPurchaseAndConfiguredMCC(t *testing.T) {
	var mu sync.Mutex
	var seen []*fraudv1.TransactionRequest
	server := &Server{Repo: newMemory(), Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: fakeLedger{},
		Fraud: fakeFraud{approved: true, mu: &mu, seen: &seen}, DefaultMCC: "5411"}
	card := issue(t, server)
	if _, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k", Amount: "600.00", Merchant: "DECLINE"}); err != nil {
		t.Fatal(err)
	}
	if len(seen) != 1 || seen[0].GetTransactionType() != CardPurchase || seen[0].GetMerchantCategory() != "5411" || seen[0].GetAmount() != 600 {
		t.Fatalf("fraud request %v", seen)
	}
	if _, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{
		CardToken: card.Token, IdempotencyKey: "groceries", Amount: "12.00", Merchant: "Market", MerchantCategory: "5812",
	}); err != nil {
		t.Fatal(err)
	}
	if len(seen) != 2 || seen[1].GetMerchantCategory() != "5812" {
		t.Fatalf("explicit category %v", seen)
	}
	if _, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{
		CardToken: card.Token, IdempotencyKey: "bad", Amount: "12.00", Merchant: "Market", MerchantCategory: "54",
	}); status.Code(err) != codes.InvalidArgument {
		t.Fatalf("invalid category: %v", err)
	}
	if _, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{
		CardToken: card.Token, IdempotencyKey: "groceries", Amount: "12.00", Merchant: "Market", MerchantCategory: "5411",
	}); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("reused key with a different category: %v", err)
	}
}

func TestLegacyAuthorizationWithoutStoredCategoryReplays(t *testing.T) {
	repo := newMemory()
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: fakeLedger{},
		Fraud: fakeFraud{approved: true}, DefaultMCC: "5999"}
	card := issue(t, server)
	legacy := Authorization{
		ID: "legacy", CardToken: card.Token, Key: "old", Amount: "4.00", Merchant: "Shop",
		State: StateFinal, Approved: true, Reason: "approved",
	}
	if claimed, err := repo.ClaimAuthorization(context.Background(), legacy, time.Minute); err != nil || !claimed {
		t.Fatal(err, claimed)
	}
	got, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{
		CardToken: card.Token, IdempotencyKey: "old", Amount: "4.00", Merchant: "Shop",
	})
	if err != nil || !got.GetApproved() || got.GetReason() != "approved" {
		t.Fatal(err, got)
	}
	if _, err := server.Authorize(signedIn(t), &cardsv1.AuthorizeRequest{
		CardToken: card.Token, IdempotencyKey: "old", Amount: "4.00", Merchant: "Shop", MerchantCategory: "5812",
	}); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("legacy key with a new category: %v", err)
	}
}

func TestListCardsReturnsOnlyTheSignedInCustomer(t *testing.T) {
	repo := newMemory()
	if err := repo.InsertCard(context.Background(), 7, Card{Token: "mine", AccountID: 4, LastFour: "1111"}); err != nil {
		t.Fatal(err)
	}
	if err := repo.InsertCard(context.Background(), 8, Card{Token: "theirs", AccountID: 9, LastFour: "2222"}); err != nil {
		t.Fatal(err)
	}
	server := &Server{Repo: repo, Secret: []byte("secret")}
	listed, err := server.ListCards(signedIn(t), &cardsv1.ListCardsRequest{})
	if err != nil {
		t.Fatal(err)
	}
	if len(listed.Cards) != 1 || listed.Cards[0].GetToken() != "mine" || listed.Cards[0].GetLastFour() != "1111" {
		t.Fatalf("listed %+v", listed.Cards)
	}
}

func token(t *testing.T) string {
	t.Helper()
	return tokenFor(t, 7)
}

func tokenFor(t *testing.T, user int64) string {
	t.Helper()
	signed, err := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"userId": fmt.Sprint(user), "exp": time.Now().Add(time.Hour).Unix()}).SignedString([]byte("secret"))
	if err != nil {
		t.Fatal(err)
	}
	return signed
}

type failingLedger struct{ err error }

func (failingLedger) Owns(context.Context, string, int64) error { return nil }
func (f failingLedger) Withdraw(context.Context, int64, int64, string, string, string) error {
	return fmt.Errorf("movement RESERVE: %w", f.err)
}

func TestAuthorizeDistinguishesLedgerOutageFromInsufficientFunds(t *testing.T) {
	repo := newMemory()
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Fraud: fakeFraud{approved: true}, Ledger: fakeLedger{}}
	ctx := signedIn(t)
	card := issue(t, server)
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k1", Amount: "5.00", Merchant: "Cafe"}

	for _, code := range []codes.Code{codes.Unavailable, codes.DeadlineExceeded, codes.Internal} {
		server.Ledger = failingLedger{err: status.Error(code, "down")}
		if _, err := server.Authorize(ctx, request); status.Code(err) != codes.Unavailable {
			t.Fatalf("ledger %v: got %v, want Unavailable", code, err)
		}
		if item := repo.only(t); item.State == StateFinal {
			t.Fatalf("ledger %v: an outcome was recorded: %+v", code, item)
		}
	}

	server.Ledger = failingLedger{err: status.Error(codes.FailedPrecondition, "insufficient")}
	declined, err := server.Authorize(ctx, request)
	if err != nil || declined.Approved || declined.Reason != "insufficient funds" {
		t.Fatal(err, declined)
	}
}

func TestRetryAfterLedgerOutageReplaysTheSameOperation(t *testing.T) {
	ledger := &recordingLedger{errs: []error{status.Error(codes.Unavailable, "down")}}
	var mu sync.Mutex
	var screened []*fraudv1.TransactionRequest
	server := &Server{Repo: newMemory(), Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger,
		Fraud: fakeFraud{approved: true, mu: &mu, seen: &screened}}
	card := issue(t, server)
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k", Amount: "5.00", Merchant: "Cafe"}
	if _, err := server.Authorize(signedIn(t), request); status.Code(err) != codes.Unavailable {
		t.Fatal(err)
	}
	approved, err := server.Authorize(signedIn(t), request)
	if err != nil || !approved.Approved {
		t.Fatal(err, approved)
	}
	want := OperationID(card.Token, "k")
	if len(ledger.calls) != 2 || ledger.calls[0] != want || ledger.calls[1] != want {
		t.Fatalf("ledger operations %v, want %s twice", ledger.calls, want)
	}
	if len(screened) != 1 {
		t.Fatalf("a resumed authorization was screened again: %d", len(screened))
	}
}

func TestCommitTimeoutAfterLedgerCommittedIsNotChargedTwice(t *testing.T) {
	ledger := &recordingLedger{afterApply: []error{status.Error(codes.DeadlineExceeded, "commit timed out")}}
	repo := newMemory()
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger, Fraud: fakeFraud{approved: true}}
	card := issue(t, server)
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k", Amount: "5.00", Merchant: "Cafe"}
	if _, err := server.Authorize(signedIn(t), request); status.Code(err) != codes.Unavailable {
		t.Fatal(err)
	}
	if item := repo.only(t); item.State != StateLedger {
		t.Fatalf("ambiguous commit must stay unfinished, got %+v", item)
	}
	approved, err := server.Authorize(signedIn(t), request)
	if err != nil || !approved.Approved {
		t.Fatal(err, approved)
	}
	if len(ledger.moved) != 1 || ledger.calls[0] != ledger.calls[1] {
		t.Fatalf("moved %v via %v", ledger.moved, ledger.calls)
	}
}

func TestConcurrentAuthorizationsWithOneKeyMoveMoneyOnce(t *testing.T) {
	ledger := &recordingLedger{hold: make(chan struct{})}
	repo := newMemory()
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger, Fraud: fakeFraud{approved: true}}
	card := issue(t, server)
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "same", Amount: "5.00", Merchant: "Cafe"}
	ctx := signedIn(t)

	const attempts = 8
	var wg sync.WaitGroup
	results := make(chan error, attempts)
	for range attempts {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := server.Authorize(ctx, request)
			results <- err
		}()
	}
	// Let the other attempts see the claimed row before the owner reaches the ledger.
	time.Sleep(50 * time.Millisecond)
	close(ledger.hold)
	wg.Wait()
	close(results)
	var ok, inProgress int
	for err := range results {
		switch status.Code(err) {
		case codes.OK:
			ok++
		case codes.Aborted:
			inProgress++
		default:
			t.Fatalf("unexpected %v", err)
		}
	}
	if ok < 1 || ok+inProgress != attempts {
		t.Fatalf("ok %d in progress %d", ok, inProgress)
	}
	if len(ledger.calls) != 1 || len(ledger.moved) != 1 {
		t.Fatalf("ledger calls %v", ledger.calls)
	}
	final, err := server.Authorize(ctx, request)
	if err != nil || !final.Approved || final.Id != OperationID(card.Token, "same") {
		t.Fatal(err, final)
	}
}

func TestExpiredLeaseIsResumedWithTheSameOperation(t *testing.T) {
	ledger := &recordingLedger{}
	repo := newMemory()
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger, Fraud: fakeFraud{approved: true}}
	card := issue(t, server)
	// A crashed attempt left a LEDGER row behind with a live lease.
	stale := Authorization{ID: OperationID(card.Token, "k"), CardToken: card.Token, Key: "k", Amount: "5.00", Merchant: "Cafe", State: StateLedger}
	if _, err := repo.ClaimAuthorization(context.Background(), stale, AuthorizationLease); err != nil {
		t.Fatal(err)
	}
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k", Amount: "5.00", Merchant: "Cafe"}
	if _, err := server.Authorize(signedIn(t), request); status.Code(err) != codes.Aborted {
		t.Fatalf("live lease: %v", err)
	}
	repo.now = func() time.Time { return time.Now().Add(2 * AuthorizationLease) }
	approved, err := server.Authorize(signedIn(t), request)
	if err != nil || !approved.Approved {
		t.Fatal(err, approved)
	}
	if len(ledger.calls) != 1 || ledger.calls[0] != stale.ID {
		t.Fatalf("ledger operations %v", ledger.calls)
	}
}

func TestOperationIDIsDeterministicAndKeyed(t *testing.T) {
	a := OperationID("card", "key")
	if a != OperationID("card", "key") || a == OperationID("card", "key2") || a == OperationID("card2", "key") {
		t.Fatal("operation id must depend on exactly card token and idempotency key")
	}
	if OperationID("ab", "c") == OperationID("a", "bc") {
		t.Fatal("operation id inputs must be delimited")
	}
}

func TestFreezeStopsANewAuthorizationAndKeepsASettledRetry(t *testing.T) {
	server := &Server{Repo: newMemory(), Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: fakeLedger{}, Fraud: fakeFraud{approved: true}}
	ctx := signedIn(t)
	card := issue(t, server)
	if card.Status != cardsv1.CardStatus_CARD_STATUS_ACTIVE {
		t.Fatalf("issued status %v", card.Status)
	}
	if _, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token}); status.Code(err) != codes.InvalidArgument {
		t.Fatalf("missing status: %v", err)
	}
	frozen, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_FROZEN})
	if err != nil || frozen.Status != cardsv1.CardStatus_CARD_STATUS_FROZEN {
		t.Fatal(err, frozen)
	}
	if _, err := server.Authorize(ctx, &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "new", Amount: "5.00", Merchant: "Cafe"}); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("frozen authorize: %v", err)
	}
	other := metadata.NewIncomingContext(context.Background(), metadata.Pairs("authorization", "Bearer "+tokenFor(t, 8)))
	if _, err := server.SetCardStatus(other, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_ACTIVE}); status.Code(err) != codes.NotFound {
		t.Fatalf("foreign freeze: %v", err)
	}
	if _, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_ACTIVE}); err != nil {
		t.Fatal(err)
	}
	paid, err := server.Authorize(ctx, &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "paid", Amount: "5.00", Merchant: "Cafe"})
	if err != nil || !paid.Approved {
		t.Fatal(err, paid)
	}
	if _, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_FROZEN}); err != nil {
		t.Fatal(err)
	}
	replay, err := server.Authorize(ctx, &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "paid", Amount: "5.00", Merchant: "Cafe"})
	if err != nil || replay.Id != paid.Id || !replay.Approved {
		t.Fatal(err, replay)
	}
	listed, err := server.ListCards(ctx, &cardsv1.ListCardsRequest{})
	if err != nil || len(listed.Cards) != 1 || listed.Cards[0].Status != cardsv1.CardStatus_CARD_STATUS_FROZEN {
		t.Fatalf("list %+v %v", listed, err)
	}
}

func TestFreezeStopsARetryOfAnAuthorizationThatNeverReachedTheLedger(t *testing.T) {
	repo := newMemory()
	ledger := &recordingLedger{}
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger,
		Fraud: fakeFraud{err: status.Error(codes.Unavailable, "down")}}
	ctx := signedIn(t)
	card := issue(t, server)
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k", Amount: "5.00", Merchant: "Cafe"}
	if _, err := server.Authorize(ctx, request); status.Code(err) != codes.Unavailable {
		t.Fatalf("fraud outage: %v", err)
	}
	if state := repo.only(t).State; state != StatePending {
		t.Fatalf("state after fraud outage %s, want %s", state, StatePending)
	}
	server.Fraud = fakeFraud{approved: true}
	if _, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_FROZEN}); err != nil {
		t.Fatal(err)
	}
	if _, err := server.Authorize(ctx, request); status.Code(err) != codes.FailedPrecondition {
		t.Fatalf("retry on a frozen card: %v", err)
	}
	if len(ledger.calls) != 0 {
		t.Fatalf("a frozen card reached the ledger: %v", ledger.calls)
	}
	if state := repo.only(t).State; state != StatePending {
		t.Fatalf("state after frozen retry %s, want %s", state, StatePending)
	}
	// The refusal released the lease, so the retry after unfreezing resumes the same operation at once.
	if _, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_ACTIVE}); err != nil {
		t.Fatal(err)
	}
	paid, err := server.Authorize(ctx, request)
	if err != nil || !paid.Approved {
		t.Fatal(err, paid)
	}
	if want := OperationID(card.Token, "k"); len(ledger.calls) != 1 || ledger.calls[0] != want {
		t.Fatalf("ledger operations %v, want %s once", ledger.calls, want)
	}
}

func TestFreezeStillSettlesAnAuthorizationThatReachedTheLedger(t *testing.T) {
	repo := newMemory()
	ledger := &recordingLedger{errs: []error{status.Error(codes.Unavailable, "down")}}
	server := &Server{Repo: repo, Secret: []byte("secret"), Kyc: fakeKyc{status: "APPROVED"}, Ledger: ledger, Fraud: fakeFraud{approved: true}}
	ctx := signedIn(t)
	card := issue(t, server)
	request := &cardsv1.AuthorizeRequest{CardToken: card.Token, IdempotencyKey: "k", Amount: "5.00", Merchant: "Cafe"}
	if _, err := server.Authorize(ctx, request); status.Code(err) != codes.Unavailable {
		t.Fatalf("ledger outage: %v", err)
	}
	if state := repo.only(t).State; state != StateLedger {
		t.Fatalf("state after ledger outage %s, want %s", state, StateLedger)
	}
	if _, err := server.SetCardStatus(ctx, &cardsv1.SetCardStatusRequest{CardToken: card.Token, Status: cardsv1.CardStatus_CARD_STATUS_FROZEN}); err != nil {
		t.Fatal(err)
	}
	settled, err := server.Authorize(ctx, request)
	if err != nil || !settled.Approved {
		t.Fatal(err, settled)
	}
	if len(ledger.calls) != 2 {
		t.Fatalf("ledger operations %v, want the same operation replayed once", ledger.calls)
	}
}

type failingStatusRepo struct {
	*memory
	err error
}

func (r failingStatusRepo) SetCardStatus(context.Context, int64, string, string) (Card, error) {
	return Card{}, r.err
}

func TestSetCardStatusMapsStoreErrors(t *testing.T) {
	for _, tc := range []struct {
		err  error
		want codes.Code
	}{
		{sql.ErrNoRows, codes.NotFound},
		{errors.New("connection reset"), codes.Internal},
	} {
		server := &Server{Repo: failingStatusRepo{memory: newMemory(), err: tc.err}, Secret: []byte("secret")}
		_, err := server.SetCardStatus(signedIn(t), &cardsv1.SetCardStatusRequest{CardToken: "tok", Status: cardsv1.CardStatus_CARD_STATUS_FROZEN})
		if status.Code(err) != tc.want {
			t.Fatalf("store error %v: got %v, want %v", tc.err, err, tc.want)
		}
	}
}
