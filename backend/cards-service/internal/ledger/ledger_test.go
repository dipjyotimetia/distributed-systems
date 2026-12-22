package ledger

import (
	"context"
	"net"
	"strings"
	"sync"
	"testing"

	ledgerv1 "github.com/dipjyotimetia/distributed-systems/backend/cards-service/gen/ledger/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type captureLedger struct {
	ledgerv1.UnimplementedAccountLedgerServer
	signature string
}

func (c *captureLedger) ApplyMovement(ctx context.Context, _ *ledgerv1.MovementRequest) (*ledgerv1.MovementResult, error) {
	values := metadata.ValueFromIncomingContext(ctx, "x-movement-signature")
	if len(values) > 0 {
		c.signature = values[0]
	}
	return &ledgerv1.MovementResult{}, nil
}

func TestWithdrawSendsMovementSignature(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	recorded := &captureLedger{}
	server := grpc.NewServer()
	ledgerv1.RegisterAccountLedgerServer(server, recorded)
	go server.Serve(listener)
	t.Cleanup(server.Stop)
	conn, err := grpc.NewClient(listener.Addr().String(), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	client := Client{Ledger: ledgerv1.NewAccountLedgerClient(conn), Secret: "secret"}
	if err := client.Withdraw(context.Background(), 7, 4, "10.50", "op-1", "Corner Cafe"); err != nil {
		t.Fatal(err)
	}
	if recorded.signature != Sign("secret", "op-1", "COMMIT", 7, 4, "10.50", "Corner Cafe") {
		t.Fatalf("signature %s", recorded.signature)
	}
}

// TestSignGoldenVectors pins the canonical string the accounts-service verifier (LedgerGrpcService) checks:
// "account-movement:v1:" + operation + ":" + action + ":" + user + ":" + from + ":" + to ("null") + ":" +
// amount at scale 2. The expected values were computed independently, e.g.
//
//	printf 'account-movement:v1:3f2b8c4e-1d2a-4b6c-9e8f-7a6b5c4d3e2f:COMMIT:42:1001:null:125.50' |
//	  openssl dgst -sha256 -hmac 'golden-movement-secret-0123456789abcdef'
func TestSignGoldenVectors(t *testing.T) {
	const secret = "golden-movement-secret-0123456789abcdef"
	const operation = "3f2b8c4e-1d2a-4b6c-9e8f-7a6b5c4d3e2f"
	amount, err := CanonicalAmount("125.5")
	if err != nil || amount != "125.50" {
		t.Fatalf("canonical amount %q %v", amount, err)
	}
	for action, want := range map[string]string{
		"RESERVE":    "c13204b4621a279b8312953fb66eff997fc5383d8653fed1d377927cf90601f4",
		"COMMIT":     "aa15717136864b09c337c0fee3ba3d4c2d26868813a33b2a96b1ad7ead99349a",
		"COMPENSATE": "af0772b5eebec56bbbefc5ca259dce7951665a9d96f0da64a034c3652392e28d",
	} {
		if got := Sign(secret, operation, action, 42, 1001, amount, ""); got != want {
			t.Errorf("%s: signature %s, want %s", action, got, want)
		}
	}
}

// scriptedLedger fails one action with a fixed error and records every action it receives.
type scriptedLedger struct {
	ledgerv1.UnimplementedAccountLedgerServer
	mu      sync.Mutex
	actions []string
	fail    string
	err     error
}

func (s *scriptedLedger) ApplyMovement(_ context.Context, request *ledgerv1.MovementRequest) (*ledgerv1.MovementResult, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.actions = append(s.actions, request.GetAction())
	if request.GetAction() == s.fail {
		return nil, s.err
	}
	return &ledgerv1.MovementResult{}, nil
}

func serve(t *testing.T, implementation ledgerv1.AccountLedgerServer) Client {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := grpc.NewServer()
	ledgerv1.RegisterAccountLedgerServer(server, implementation)
	go server.Serve(listener)
	t.Cleanup(server.Stop)
	conn, err := grpc.NewClient(listener.Addr().String(), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return Client{Ledger: ledgerv1.NewAccountLedgerClient(conn), Secret: "secret"}
}

func TestAmbiguousCommitFailureIsNotCompensated(t *testing.T) {
	for _, code := range []codes.Code{codes.Unavailable, codes.DeadlineExceeded, codes.Internal} {
		recorded := &scriptedLedger{fail: "COMMIT", err: status.Error(code, "lost")}
		err := serve(t, recorded).Withdraw(context.Background(), 7, 4, "10.50", "op-1", "Corner Cafe")
		if !Ambiguous(err) {
			t.Fatalf("%v: error %v must stay ambiguous", code, err)
		}
		if strings.Join(recorded.actions, ",") != "RESERVE,COMMIT" {
			t.Fatalf("%v: actions %v (an ambiguous COMMIT must not be compensated)", code, recorded.actions)
		}
	}
}

func TestRefusedCommitIsCompensated(t *testing.T) {
	recorded := &scriptedLedger{fail: "COMMIT", err: status.Error(codes.Aborted, "conflict")}
	err := serve(t, recorded).Withdraw(context.Background(), 7, 4, "10.50", "op-1", "Corner Cafe")
	if err == nil || Ambiguous(err) {
		t.Fatalf("error %v", err)
	}
	if strings.Join(recorded.actions, ",") != "RESERVE,COMMIT,COMPENSATE" {
		t.Fatalf("actions %v", recorded.actions)
	}
}

func TestNarrativeSignatureMatchesTheLedgersGoldenVector(t *testing.T) {
	// LedgerSignatureVectorsTest.oneSidedNarrative.
	const want = "11b11caf5fb179f12604dabca3e0031bfc233b69447d6899fb1e91f2fc9aed6e"
	if got := Sign("ledger-golden-vector-secret-0123456789", "3f2a1c4e-8b7d-4e6f-9a01-23456789abcd", "RESERVE", 42, 1001, "25.00", "Cash out"); got != want {
		t.Fatalf("signature = %s, want %s", got, want)
	}
}

func TestStatementTextIsOneShortLine(t *testing.T) {
	if got := statementText(" Corner\n\tCafe  \x00Sydney "); got != "Corner Cafe Sydney" {
		t.Fatalf("got %q", got)
	}
	if got := statementText(strings.Repeat("é", 200)); len([]rune(got)) != maxNarrative {
		t.Fatalf("got %d characters", len([]rune(got)))
	}
	if got := statementText(" \n "); got != "" {
		t.Fatalf("got %q", got)
	}
}
