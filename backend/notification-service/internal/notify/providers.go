package notify

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

// ErrNotConfigured means the channel has no credentials or no destination.
// Callers record the delivery as skipped. It is not a provider failure.
var ErrNotConfigured = errors.New("notification channel is not configured")

type TransactionInfo struct {
	TransactionID string
	Currency      string
	UserID        string
	Amount        float64
	Type          string
	Status        string
}

func (txn TransactionInfo) formattedAmount() string {
	if txn.Currency == "" {
		return fmt.Sprintf("$%.2f", txn.Amount)
	}
	return fmt.Sprintf("%s %.2f", txn.Currency, txn.Amount)
}

type Notifier struct {
	client          *http.Client
	sendgridKey     string
	sendgridURL     string
	sendgridFrom    string
	sendgridTo      string
	twilioSID       string
	twilioBaseURL   string
	twilioToken     string
	twilioFrom      string
	twilioTo        string
	slackWebhookURL string
}

func NewNotifier() *Notifier {
	n := &Notifier{
		client:          &http.Client{Timeout: 5 * time.Second, Transport: otelhttp.NewTransport(http.DefaultTransport)},
		sendgridKey:     os.Getenv("SENDGRID_API_KEY"),
		sendgridFrom:    os.Getenv("SENDGRID_FROM"),
		sendgridTo:      os.Getenv("SENDGRID_TO"),
		twilioSID:       os.Getenv("TWILIO_ACCOUNT_SID"),
		twilioToken:     os.Getenv("TWILIO_AUTH_TOKEN"),
		twilioFrom:      os.Getenv("TWILIO_FROM"),
		twilioTo:        os.Getenv("TWILIO_TO"),
		slackWebhookURL: os.Getenv("SLACK_WEBHOOK_URL"),
	}
	if n.sendgridKey != "" && n.sendgridFrom != "" && n.sendgridTo != "" {
		n.sendgridURL = os.Getenv("SENDGRID_API_URL")
		if n.sendgridURL == "" {
			n.sendgridURL = "https://api.sendgrid.com/v3/mail/send"
		}
	}
	if n.twilioSID != "" && n.twilioToken != "" && n.twilioFrom != "" && n.twilioTo != "" {
		n.twilioBaseURL = strings.TrimRight(os.Getenv("TWILIO_API_BASE_URL"), "/")
		if n.twilioBaseURL == "" {
			n.twilioBaseURL = "https://api.twilio.com"
		}
	}
	return n
}

// Configured reports whether a channel has credentials and a destination.
// An unset channel is not called.
func (n *Notifier) Configured(channel string) bool {
	switch channel {
	case "email":
		return n.sendgridKey != "" && n.sendgridFrom != "" && n.sendgridTo != "" && n.sendgridURL != ""
	case "sms":
		return n.twilioSID != "" && n.twilioToken != "" && n.twilioFrom != "" && n.twilioTo != "" && n.twilioBaseURL != ""
	case "slack":
		return n.slackWebhookURL != ""
	default:
		return false
	}
}

var Channels = [...]string{"email", "sms", "slack"}

func (n *Notifier) Deliver(ctx context.Context, channel string, txn TransactionInfo) error {
	switch channel {
	case "email":
		return n.sendEmail(ctx, txn)
	case "sms":
		return n.sendSMS(ctx, txn)
	case "slack":
		return n.sendSlack(ctx, txn)
	default:
		return fmt.Errorf("unknown notification channel %q", channel)
	}
}

type ProviderStatus int

func (status ProviderStatus) Error() string {
	return fmt.Sprintf("provider returned HTTP %d", status)
}

func (status ProviderStatus) Retriable() bool {
	return status == 408 || status == 429 || status >= 500
}

func (n *Notifier) sendEmail(ctx context.Context, txn TransactionInfo) error {
	if !n.Configured("email") {
		return ErrNotConfigured
	}
	body := map[string]interface{}{
		"personalizations": []map[string]interface{}{
			{"to": []map[string]string{{"email": n.sendgridTo}}},
		},
		"from":    map[string]string{"email": n.sendgridFrom},
		"subject": fmt.Sprintf("Transaction %s: %s", txn.Status, txn.TransactionID),
		"content": []map[string]string{
			{
				"type":  "text/plain",
				"value": fmt.Sprintf("Transaction %s of %s (%s) is %s.", txn.TransactionID, txn.formattedAmount(), txn.Type, txn.Status),
			},
		},
	}
	payload, _ := json.Marshal(body)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, n.sendgridURL, bytes.NewReader(payload))
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+n.sendgridKey)
	req.Header.Set("Content-Type", "application/json")

	return n.send(req)
}

func (n *Notifier) sendSMS(ctx context.Context, txn TransactionInfo) error {
	if !n.Configured("sms") {
		return ErrNotConfigured
	}
	endpoint := fmt.Sprintf("%s/2010-04-01/Accounts/%s/Messages.json", n.twilioBaseURL, n.twilioSID)

	form := url.Values{}
	form.Set("To", n.twilioTo)
	form.Set("From", n.twilioFrom)
	form.Set("Body", fmt.Sprintf("Apex Banking: your %s of %s is %s (ref: %s)", txn.Type, txn.formattedAmount(), txn.Status, txn.TransactionID))

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return err
	}
	req.SetBasicAuth(n.twilioSID, n.twilioToken)
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	return n.send(req)
}

func (n *Notifier) sendSlack(ctx context.Context, txn TransactionInfo) error {
	if !n.Configured("slack") {
		return ErrNotConfigured
	}
	body := map[string]string{
		"text":     fmt.Sprintf("[%s] Transaction %s: %s %s", txn.Status, txn.TransactionID, txn.formattedAmount(), txn.Type),
		"channel":  "#transaction-alerts",
		"username": "apex-banking-bot",
	}
	payload, _ := json.Marshal(body)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, n.slackWebhookURL, bytes.NewReader(payload))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")

	return n.send(req)
}

func (n *Notifier) send(req *http.Request) error {
	resp, err := n.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return ProviderStatus(resp.StatusCode)
	}
	return nil
}
