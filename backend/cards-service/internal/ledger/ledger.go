package ledger

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"math/big"
	"strings"
	"unicode"

	ledgerv1 "github.com/dipjyotimetia/distributed-systems/backend/cards-service/gen/ledger/v1"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type API interface {
	Owns(ctx context.Context, authorization string, account int64) error
	// Withdraw takes a card payment from the account. merchant is what the customer's statement says.
	Withdraw(ctx context.Context, user, account int64, amount, operation, merchant string) error
}

func CanonicalAmount(raw string) (string, error) {
	value, ok := new(big.Rat).SetString(strings.TrimSpace(raw))
	if !ok || value.Sign() <= 0 {
		return "", fmt.Errorf("invalid amount")
	}
	return value.FloatString(2), nil
}

// Sign signs a one-sided movement. A narrative is part of the signed text, in Base64 (LedgerGrpcService.canonical).
func Sign(secret, operation, action string, user, from int64, amount, narrative string) string {
	mac := hmac.New(sha256.New, []byte(secret))
	fmt.Fprintf(mac, "account-movement:v1:%s:%s:%d:%d:null:%s", operation, action, user, from, amount)
	if narrative != "" {
		fmt.Fprintf(mac, ":text:%s:", base64.StdEncoding.EncodeToString([]byte(narrative)))
	}
	return hex.EncodeToString(mac.Sum(nil))
}

// maxNarrative is in runes. The ledger accepts 140 UTF-16 units, and a rune takes at most two.
const maxNarrative = 70

// statementText makes a merchant name fit for a statement: one line, no control characters, not too long.
func statementText(merchant string) string {
	text := strings.Join(strings.FieldsFunc(strings.ToValidUTF8(merchant, ""), func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r)
	}), " ")
	if runes := []rune(text); len(runes) > maxNarrative {
		text = strings.TrimSpace(string(runes[:maxNarrative]))
	}
	return text
}

type Client struct {
	Ledger ledgerv1.AccountLedgerClient
	Secret string
}

func (c Client) Owns(ctx context.Context, authorization string, account int64) error {
	ctx = metadata.AppendToOutgoingContext(ctx, "authorization", authorization)
	_, err := c.Ledger.GetAccount(ctx, &ledgerv1.GetAccountRequest{AccountId: account})
	if err != nil {
		return fmt.Errorf("account %d is not owned", account)
	}
	return nil
}

func (c Client) Withdraw(ctx context.Context, user, account int64, amount, operation, merchant string) error {
	narrative := statementText(merchant)
	if err := c.action(ctx, "RESERVE", user, account, amount, operation, narrative); err != nil {
		return err
	}
	if err := c.action(ctx, "COMMIT", user, account, amount, operation, narrative); err != nil {
		if Ambiguous(err) {
			// The COMMIT may have been applied (for example, it timed out after the ledger committed).
			// Compensating now could fight a posted movement; leave the reservation for a retry, which
			// replays RESERVE and COMMIT with the same operation id idempotently.
			return err
		}
		// The ledger refused the COMMIT: release the hold.
		_ = c.action(ctx, "COMPENSATE", user, account, amount, operation, narrative)
		return err
	}
	return nil
}

// Ambiguous reports whether a ledger error is a transport or server failure that says nothing about
// whether the movement was applied, as opposed to a business refusal (invalid argument, permission
// denied, not found, aborted, failed precondition).
func Ambiguous(err error) bool {
	switch status.Code(err) {
	case codes.Unavailable, codes.DeadlineExceeded, codes.Internal, codes.Unknown, codes.Canceled:
		return true
	}
	return false
}

func (c Client) action(ctx context.Context, action string, user, account int64, amount, operation, narrative string) error {
	ctx = metadata.AppendToOutgoingContext(ctx, "x-movement-signature", Sign(c.Secret, operation, action, user, account, amount, narrative))
	request := &ledgerv1.MovementRequest{
		OperationId: operation, Action: action, UserId: user, FromAccountId: &account, Amount: amount,
	}
	if narrative != "" {
		request.FromNarrative = &narrative
	}
	_, err := c.Ledger.ApplyMovement(ctx, request)
	if err != nil {
		return fmt.Errorf("movement %s: %w", action, err)
	}
	return nil
}
