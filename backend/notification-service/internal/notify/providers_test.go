package notify

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func clearProviders(t *testing.T) {
	t.Helper()
	for _, key := range []string{
		"SENDGRID_API_KEY", "SENDGRID_FROM", "SENDGRID_TO", "SENDGRID_API_URL",
		"TWILIO_ACCOUNT_SID", "TWILIO_AUTH_TOKEN", "TWILIO_FROM", "TWILIO_TO", "TWILIO_API_BASE_URL",
		"SLACK_WEBHOOK_URL",
	} {
		t.Setenv(key, "")
	}
}

func TestUnconfiguredChannelsAreNotCalled(t *testing.T) {
	clearProviders(t)
	called := false
	server := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
		called = true
	}))
	defer server.Close()
	n := NewNotifier()
	n.client = server.Client()
	txn := TransactionInfo{TransactionID: "18", Amount: 10, Type: "DEPOSIT", Status: "COMPLETED"}
	for _, channel := range Channels {
		if n.Configured(channel) {
			t.Fatalf("%s configured with an empty environment", channel)
		}
		if err := n.Deliver(context.Background(), channel, txn); err != ErrNotConfigured {
			t.Fatalf("%s: %v", channel, err)
		}
	}
	if called {
		t.Fatal("an unconfigured channel called a provider")
	}
}

func TestConfiguredEmailUsesTheDeclaredRecipient(t *testing.T) {
	clearProviders(t)
	var auth, contentType string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		text := string(body)
		if !strings.Contains(text, "customer@bank.test") || strings.Contains(text, "customer@example.com") {
			t.Errorf("recipient %s", text)
		}
		if !strings.Contains(text, "Transaction 18 of $25.00 (TRANSFER) is COMPLETED.") {
			t.Errorf("body %s", text)
		}
		auth, contentType = r.Header.Get("Authorization"), r.Header.Get("Content-Type")
		w.WriteHeader(http.StatusAccepted)
	}))
	defer server.Close()
	t.Setenv("SENDGRID_API_KEY", "synthetic-sendgrid-key")
	t.Setenv("SENDGRID_FROM", "alerts@bank.test")
	t.Setenv("SENDGRID_TO", "customer@bank.test")
	t.Setenv("SENDGRID_API_URL", server.URL)
	n := NewNotifier()
	if !n.Configured("email") {
		t.Fatal("email not configured")
	}
	err := n.Deliver(context.Background(), "email", TransactionInfo{
		TransactionID: "18", Amount: 25, Type: "TRANSFER", Status: "COMPLETED",
	})
	if err != nil {
		t.Fatal(err)
	}
	if auth != "Bearer synthetic-sendgrid-key" || contentType != "application/json" {
		t.Fatalf("auth %q type %q", auth, contentType)
	}
}
