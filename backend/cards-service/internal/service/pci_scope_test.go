package service

import (
	"reflect"
	"regexp"
	"testing"

	cardsv1 "github.com/dipjyotimetia/distributed-systems/backend/cards-service/gen/cards/v1"
)

// cards-service is deliberately outside PCI DSS cardholder-data scope: it issues a
// token and a last-four display value and never holds a PAN, expiry, CVV or PIN
// (docs/security-architecture.md, "PCI scope"). These tests fail if the contract or the
// domain model grows a field that could carry cardholder data, so adding one forces a
// conscious scope decision (tokenised vault, AES-GCM at rest) rather than a drift.
var cardholderData = regexp.MustCompile(`(?i)(^|_)(pan|primary_account_number|card_?number|cvv|cvc|cvv2|cid|pin|track[12]?|expiry|exp_?(month|year|date))($|_)`)

func TestCardsContractCarriesNoCardholderData(t *testing.T) {
	messages := cardsv1.File_cards_cards_proto.Messages()
	for i := 0; i < messages.Len(); i++ {
		message := messages.Get(i)
		fields := message.Fields()
		for j := 0; j < fields.Len(); j++ {
			name := string(fields.Get(j).Name())
			if cardholderData.MatchString(name) {
				t.Errorf("%s.%s looks like cardholder data; cards-service must stay out of PCI scope", message.Name(), name)
			}
		}
	}
}

func TestCardDomainModelCarriesNoCardholderData(t *testing.T) {
	for _, value := range []any{Card{}, Authorization{}} {
		typ := reflect.TypeOf(value)
		for i := 0; i < typ.NumField(); i++ {
			if cardholderData.MatchString(toSnake(typ.Field(i).Name)) {
				t.Errorf("%s.%s looks like cardholder data", typ.Name(), typ.Field(i).Name)
			}
		}
	}
}

func TestCardPatternMatchesTheFieldsItGuardsAgainst(t *testing.T) {
	for _, name := range []string{"pan", "card_number", "cardnumber", "cvv", "cvv2", "expiry", "exp_month", "pin", "track2"} {
		if !cardholderData.MatchString(name) {
			t.Errorf("%q should be flagged", name)
		}
	}
	for _, name := range []string{"token", "last_four", "account_id", "idempotency_key", "card_token", "amount", "merchant", "merchant_category", "status", "issued_at"} {
		if cardholderData.MatchString(name) {
			t.Errorf("%q should not be flagged", name)
		}
	}
}

func TestIssuedCardExposesTokenAccountLastFourAndStatus(t *testing.T) {
	typ := reflect.TypeOf(cardsv1.Card{})
	var exported []string
	for i := 0; i < typ.NumField(); i++ {
		if typ.Field(i).IsExported() {
			exported = append(exported, typ.Field(i).Name)
		}
	}
	want := []string{"Token", "AccountId", "LastFour", "Status", "IssuedAt"}
	if !reflect.DeepEqual(exported, want) {
		t.Fatalf("Card message fields = %v, want %v", exported, want)
	}
	if got := len(lastFour()); got != 4 {
		t.Fatalf("lastFour() = %d characters, want 4", got)
	}
}

func toSnake(name string) string {
	return regexp.MustCompile(`([a-z0-9])([A-Z])`).ReplaceAllString(name, "${1}_${2}")
}
