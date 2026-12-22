package service

import (
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"fmt"
	"math/big"
	"regexp"
	"strings"
	"time"

	cardsv1 "github.com/dipjyotimetia/distributed-systems/backend/cards-service/gen/cards/v1"
	"github.com/dipjyotimetia/distributed-systems/backend/cards-service/internal/auth"
	"github.com/dipjyotimetia/distributed-systems/backend/cards-service/internal/ledger"
	fraudv1 "github.com/dipjyotimetia/distributed-systems/backend/fraud-service/gen/fraud/v1"
	kycv1 "github.com/dipjyotimetia/distributed-systems/backend/kyc-service/gen/kyc/v1"
	"github.com/google/uuid"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type Card struct {
	Token, LastFour, Status string
	AccountID               int64
	IssuedAt                time.Time
}

const (
	// StatusActive is the issued state. An empty status is treated as active so rows written
	// before the column existed keep authorizing.
	StatusActive = "ACTIVE"
	StatusFrozen = "FROZEN"
)

// Authorization states. A row is claimed as PENDING before anything else happens, moves to LEDGER once
// fraud screening approved it (so a resumed attempt never re-screens a request whose funds may already be
// reserved), and ends FINAL with the approved or declined outcome.
const (
	StatePending = "PENDING"
	StateLedger  = "LEDGER"
	StateFinal   = "FINAL"
)

type Authorization struct {
	ID, CardToken, Key, Amount, Merchant, MerchantCategory, Reason string
	Approved                                                       bool
	State                                                          string
}

var merchantCategoryCode = regexp.MustCompile(`^[0-9]{4}$`)

// merchantCategory returns the ISO 18245 code to screen and store. An empty
// request uses fallback (CARD_DEFAULT_MCC). Anything else must be four digits.
func merchantCategory(requested, fallback string) (string, error) {
	requested = strings.TrimSpace(requested)
	if requested == "" {
		return fallback, nil
	}
	if !merchantCategoryCode.MatchString(requested) {
		return "", status.Error(codes.InvalidArgument, "merchant category must be four digits")
	}
	return requested, nil
}

// Repository persists cards and authorizations. The authorization methods implement a claim protocol on
// the unique (card_token, idempotency_key) key, so concurrent or retried requests with the same key never
// record two outcomes and only ever reach the ledger with the same operation.
type Repository interface {
	InsertCard(context.Context, int64, Card) error
	ListCards(context.Context, int64) ([]Card, error)
	FindCard(context.Context, int64, string) (Card, error)
	SetCardStatus(context.Context, int64, string, string) (Card, error)
	FindAuthorization(ctx context.Context, token, key string) (Authorization, bool, error)
	// ClaimAuthorization inserts item (state PENDING) holding a lease for the given duration. It returns
	// false, without error, when a row with the same (card_token, idempotency_key) already exists.
	ClaimAuthorization(ctx context.Context, item Authorization, lease time.Duration) (bool, error)
	// AcquireAuthorization takes over an unfinished (PENDING or LEDGER) authorization whose lease has
	// expired. It returns false when the row is final or another attempt still holds the lease.
	AcquireAuthorization(ctx context.Context, token, key string, lease time.Duration) (bool, error)
	// UpdateAuthorization stores item's state and outcome. With release it also ends the lease, so that a
	// retry can resume an unfinished authorization at once; otherwise the current lease is kept. A FINAL
	// row is never changed again.
	UpdateAuthorization(ctx context.Context, item Authorization, release bool) error
}

// AuthorizationLease bounds how long one attempt owns an unfinished authorization. A retry that arrives
// while the lease is held is told the authorization is in progress; once it expires (for example because
// the owning process crashed) a retry resumes it with the same ledger operation.
const AuthorizationLease = 30 * time.Second

// operationNamespace is the fixed UUIDv5 namespace of card authorization ledger operations. Changing it
// would give unfinished authorizations a new operation id, so it must never change.
var operationNamespace = uuid.MustParse("6f1c3b52-8a4e-4d4b-9a57-2f0f6b8f1c11")

// OperationID derives the ledger operation (and authorization) id from the card and the idempotency key,
// so every attempt for the same key replays the same, idempotent, ledger movement.
func OperationID(cardToken, idempotencyKey string) string {
	return uuid.NewSHA1(operationNamespace, []byte(cardToken+"\x00"+idempotencyKey)).String()
}

// CardPurchase is the fraud-service transaction type of a card authorization.
const CardPurchase = "CARD_PURCHASE"

type Server struct {
	cardsv1.UnimplementedCardsServer
	Repo   Repository
	Secret []byte
	Ledger ledger.API
	Fraud  fraudv1.FraudCheckerClient
	Kyc    kycv1.KycClient
	// DefaultMCC is the merchant category used when AuthorizeRequest omits merchant_category.
	// It comes from CARD_DEFAULT_MCC.
	DefaultMCC string
}

func (s *Server) IssueCard(ctx context.Context, request *cardsv1.IssueCardRequest) (*cardsv1.Card, error) {
	customer, authorization, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return nil, err
	}
	if request.GetAccountId() < 1 {
		return nil, status.Error(codes.InvalidArgument, "account is required")
	}
	if err := s.requireApproved(ctx, authorization); err != nil {
		return nil, err
	}
	if err := s.Ledger.Owns(ctx, authorization, request.GetAccountId()); err != nil {
		return nil, status.Error(codes.PermissionDenied, "account is not owned")
	}
	card := Card{Token: uuid.NewString(), AccountID: request.GetAccountId(), LastFour: lastFour(), Status: StatusActive, IssuedAt: time.Now().UTC()}
	if err := s.Repo.InsertCard(ctx, customer, card); err != nil {
		return nil, status.Error(codes.Internal, "could not issue the card")
	}
	return toCard(card), nil
}

func (s *Server) ListCards(ctx context.Context, _ *cardsv1.ListCardsRequest) (*cardsv1.ListCardsResponse, error) {
	customer, _, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return nil, err
	}
	cards, err := s.Repo.ListCards(ctx, customer)
	if err != nil {
		return nil, status.Error(codes.Internal, "could not list cards")
	}
	response := &cardsv1.ListCardsResponse{Cards: make([]*cardsv1.Card, 0, len(cards))}
	for _, card := range cards {
		response.Cards = append(response.Cards, toCard(card))
	}
	return response, nil
}

func (s *Server) SetCardStatus(ctx context.Context, request *cardsv1.SetCardStatusRequest) (*cardsv1.Card, error) {
	customer, _, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return nil, err
	}
	next, ok := domainStatus(request.GetStatus())
	if !ok || request.GetCardToken() == "" {
		return nil, status.Error(codes.InvalidArgument, "card token and status are required")
	}
	card, err := s.Repo.SetCardStatus(ctx, customer, request.GetCardToken(), next)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, status.Error(codes.NotFound, "card not found")
	}
	if err != nil {
		return nil, status.Error(codes.Internal, "could not update the card")
	}
	return toCard(card), nil
}

func (s *Server) Authorize(ctx context.Context, request *cardsv1.AuthorizeRequest) (*cardsv1.Authorization, error) {
	customer, _, err := auth.Customer(ctx, s.Secret)
	if err != nil {
		return nil, err
	}
	amount, err := ledger.CanonicalAmount(request.GetAmount())
	if err != nil || request.GetIdempotencyKey() == "" || request.GetMerchant() == "" {
		return nil, status.Error(codes.InvalidArgument, "amount, merchant, and idempotency key are required")
	}
	category, err := merchantCategory(request.GetMerchantCategory(), s.DefaultMCC)
	if err != nil {
		return nil, err
	}
	card, err := s.Repo.FindCard(ctx, customer, request.GetCardToken())
	if err != nil {
		return nil, status.Error(codes.NotFound, "card not found")
	}
	key := request.GetIdempotencyKey()
	if card.Status == StatusFrozen {
		existing, ok, err := s.Repo.FindAuthorization(ctx, card.Token, key)
		if err != nil {
			return nil, status.Error(codes.Internal, "could not read the authorization")
		}
		if !ok {
			return nil, status.Error(codes.FailedPrecondition, "card is frozen")
		}
		frozenCategory := existing.MerchantCategory
		if frozenCategory == "" {
			frozenCategory = s.DefaultMCC
		}
		if existing.Amount != amount || existing.Merchant != request.GetMerchant() || frozenCategory != category {
			return nil, status.Error(codes.FailedPrecondition, "idempotency key was reused")
		}
		if existing.State == StateFinal {
			return toProto(existing), nil
		}
	}
	item := Authorization{
		ID: OperationID(card.Token, key), CardToken: card.Token, Key: key,
		Amount: amount, Merchant: request.GetMerchant(), MerchantCategory: category, State: StatePending, Reason: "pending",
	}
	// Claim the key before anything else, so only the attempt holding the lease screens and moves money.
	claimed, err := s.Repo.ClaimAuthorization(ctx, item, AuthorizationLease)
	if err != nil {
		return nil, status.Error(codes.Internal, "could not store the authorization")
	}
	if !claimed {
		existing, ok, err := s.Repo.FindAuthorization(ctx, card.Token, key)
		if err != nil || !ok {
			return nil, status.Error(codes.Internal, "could not read the authorization")
		}
		storedCategory := existing.MerchantCategory
		if storedCategory == "" {
			// Rows written before merchant_category was stored were screened with the configured default.
			storedCategory = s.DefaultMCC
		}
		if existing.Amount != amount || existing.Merchant != request.GetMerchant() || storedCategory != category {
			return nil, status.Error(codes.FailedPrecondition, "idempotency key was reused")
		}
		if existing.State == StateFinal {
			return toProto(existing), nil
		}
		acquired, err := s.Repo.AcquireAuthorization(ctx, card.Token, key, AuthorizationLease)
		if err != nil {
			return nil, status.Error(codes.Internal, "could not read the authorization")
		}
		if !acquired {
			// Another attempt holds the lease, or it finished in the meantime.
			if latest, ok, err := s.Repo.FindAuthorization(ctx, card.Token, key); err == nil && ok && latest.State == StateFinal {
				return toProto(latest), nil
			}
			return nil, status.Error(codes.Aborted, "authorization in progress; retry with the same idempotency key")
		}
		// Re-read after taking the lease: the previous owner may have advanced the state.
		if existing, ok, err = s.Repo.FindAuthorization(ctx, card.Token, key); err != nil || !ok {
			return nil, status.Error(codes.Internal, "could not read the authorization")
		}
		if existing.State == StateFinal {
			return toProto(existing), nil
		}
		item = existing
	}
	return s.resume(ctx, customer, card, item, card.Status == StatusFrozen)
}

// resume drives a claimed authorization to its outcome. Every step can be repeated: the ledger operation
// id is derived from the idempotency key, and the ledger replays RESERVE and COMMIT of one operation.
//
// On a frozen card only an authorization that already reached the ledger (LEDGER) is finished, so that its
// hold settles. A PENDING one has moved no money: like a new authorization it is refused, and its lease is
// released so that a retry after the card is unfrozen resumes it with the same operation.
func (s *Server) resume(ctx context.Context, customer int64, card Card, item Authorization, frozen bool) (*cardsv1.Authorization, error) {
	if item.State == StatePending && frozen {
		s.release(ctx, item)
		return nil, status.Error(codes.FailedPrecondition, "card is frozen")
	}
	if item.State == StatePending {
		approved, reason := true, "approved"
		if s.Fraud != nil {
			category := item.MerchantCategory
			if category == "" {
				category = s.DefaultMCC
			}
			response, err := s.Fraud.CheckTransaction(ctx, &fraudv1.TransactionRequest{
				AccountId: fmt.Sprint(card.AccountID), UserId: fmt.Sprint(customer), Amount: mustFloat(item.Amount),
				TransactionType: CardPurchase, MerchantCategory: category,
			})
			if err != nil {
				s.release(ctx, item)
				return nil, status.Error(codes.Unavailable, "fraud screening unavailable")
			}
			if !response.GetApproved() {
				approved, reason = false, response.GetReason()
			} else if text := strings.TrimSpace(response.GetReason()); text != "" {
				reason = text
			}
		}
		if !approved {
			// A PENDING authorization has never reached the ledger, so there is nothing to release.
			item.State, item.Approved, item.Reason = StateFinal, false, reason
			return s.finish(ctx, item)
		}
		item.Reason = reason
		item.State = StateLedger
		if err := s.Repo.UpdateAuthorization(ctx, item, false); err != nil {
			return nil, status.Error(codes.Internal, "could not store the authorization")
		}
	}
	if err := s.Ledger.Withdraw(ctx, customer, card.AccountID, item.Amount, item.ID, item.Merchant); err != nil {
		if ledgerUnavailable(err) {
			// A transport or server failure says nothing about the movement; it may even have been
			// committed. Keep the authorization unfinished: a retry with the same idempotency key replays
			// the same operation, which the ledger applies at most once.
			s.release(ctx, item)
			return nil, status.Error(codes.Unavailable, "ledger unavailable")
		}
		item.State, item.Approved, item.Reason = StateFinal, false, "insufficient funds"
		return s.finish(ctx, item)
	}
	item.State, item.Approved = StateFinal, true
	if item.Reason == "" || item.Reason == "pending" {
		item.Reason = "approved"
	}
	return s.finish(ctx, item)
}

func (s *Server) finish(ctx context.Context, item Authorization) (*cardsv1.Authorization, error) {
	if err := s.Repo.UpdateAuthorization(ctx, item, true); err != nil {
		return nil, status.Error(codes.Internal, "could not store the authorization")
	}
	return toProto(item), nil
}

// release gives up this attempt's lease without changing the state, so that a retry resumes at once. If it
// fails, the retry only waits for the lease to expire.
func (s *Server) release(ctx context.Context, item Authorization) {
	_ = s.Repo.UpdateAuthorization(ctx, item, true)
}

// ledgerUnavailable reports whether a Withdraw error is an infrastructure failure rather than a
// business refusal (the ledger answers refusals with 4xx-style codes: invalid argument,
// permission denied, not found, aborted, failed precondition).
func ledgerUnavailable(err error) bool {
	return ledger.Ambiguous(err)
}

func (s *Server) requireApproved(ctx context.Context, authorization string) error {
	if s.Kyc == nil {
		return status.Error(codes.Unavailable, "kyc unavailable")
	}
	call := metadata.AppendToOutgoingContext(ctx, "authorization", authorization)
	response, err := s.Kyc.GetStatus(call, &kycv1.GetStatusRequest{})
	if err != nil {
		return status.Error(codes.Unavailable, "kyc unavailable")
	}
	if response.GetStatus() != "APPROVED" {
		return status.Error(codes.PermissionDenied, "kyc approval is required")
	}
	return nil
}

func toProto(item Authorization) *cardsv1.Authorization {
	return &cardsv1.Authorization{Id: item.ID, CardToken: item.CardToken, Approved: item.Approved, Reason: item.Reason, Amount: item.Amount, Merchant: item.Merchant}
}

func toCard(card Card) *cardsv1.Card {
	message := &cardsv1.Card{Token: card.Token, AccountId: card.AccountID, LastFour: card.LastFour, Status: protoStatus(card.Status)}
	if !card.IssuedAt.IsZero() {
		message.IssuedAt = card.IssuedAt.UTC().Format(time.RFC3339)
	}
	return message
}

func protoStatus(statusName string) cardsv1.CardStatus {
	if statusName == StatusFrozen {
		return cardsv1.CardStatus_CARD_STATUS_FROZEN
	}
	return cardsv1.CardStatus_CARD_STATUS_ACTIVE
}

func domainStatus(value cardsv1.CardStatus) (string, bool) {
	switch value {
	case cardsv1.CardStatus_CARD_STATUS_ACTIVE:
		return StatusActive, true
	case cardsv1.CardStatus_CARD_STATUS_FROZEN:
		return StatusFrozen, true
	default:
		return "", false
	}
}

func lastFour() string {
	n, _ := rand.Int(rand.Reader, big.NewInt(10000))
	return fmt.Sprintf("%04d", n.Int64())
}

func mustFloat(amount string) float64 {
	value, _ := new(big.Rat).SetString(amount)
	number, _ := value.Float64()
	return number
}
