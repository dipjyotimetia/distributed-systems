package httpapi

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"log"
	"math"
	"math/big"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/auth"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/bank"
	"github.com/dipjyotimetia/distributed-systems/backend/openbanking-service/internal/domain"
	"github.com/google/uuid"
)

// supportedVersion is the only endpoint version served (x-v: 1).
const supportedVersion = 1

const (
	defaultPageSize = 25
	maxPageSize     = 1000
	// upstreamTimeout bounds one CDS request's calls to accounts and transactions.
	upstreamTimeout = 25 * time.Second
)

// CDR-style error codes. They follow the urn:au-cds:error naming but are not
// guaranteed to match the published register one-for-one.
const (
	errInvalidToken    = "urn:au-cds:error:cds-all:Authorisation/InvalidAccessToken"
	errRevokedConsent  = "urn:au-cds:error:cds-all:Authorisation/RevokedConsentArrangement"
	errExpiredConsent  = "urn:au-cds:error:cds-all:Authorisation/ExpiredConsentArrangement"
	errInvalidConsent  = "urn:au-cds:error:cds-all:Authorisation/InvalidConsentArrangement"
	errInsufficient    = "urn:au-cds:error:cds-all:Authorisation/InsufficientScope"
	errInvalidAccount  = "urn:au-cds:error:cds-banking:Authorisation/InvalidBankingAccount"
	errUnsupportedVer  = "urn:au-cds:error:cds-all:Header/UnsupportedVersion"
	errInvalidVersion  = "urn:au-cds:error:cds-all:Header/InvalidVersion"
	errInvalidPage     = "urn:au-cds:error:cds-all:Field/InvalidPage"
	errInvalidPageSize = "urn:au-cds:error:cds-all:Field/InvalidPageSize"
	errInvalidDateTime = "urn:au-cds:error:cds-all:Field/InvalidDateTime"
	errUnexpected      = "urn:au-cds:error:cds-all:GeneralError/Unexpected"
	errUnavailable     = "urn:au-cds:error:cds-all:Resource/Unavailable"
)

type cdsError struct {
	Code   string `json:"code"`
	Title  string `json:"title"`
	Detail string `json:"detail"`
}

type errorEnvelope struct {
	Errors []cdsError `json:"errors"`
}

type links struct {
	Self  string  `json:"self"`
	First *string `json:"first,omitempty"`
	Prev  *string `json:"prev,omitempty"`
	Next  *string `json:"next,omitempty"`
	Last  *string `json:"last,omitempty"`
}

type meta struct {
	TotalRecords int `json:"totalRecords"`
	TotalPages   int `json:"totalPages"`
}

type envelope struct {
	Data  any   `json:"data"`
	Links links `json:"links"`
	Meta  meta  `json:"meta"`
}

// grant is an authorised request: the consent and recipient it runs under.
type grant struct {
	consent   domain.Consent
	recipient domain.Recipient
}

// result is what a CDS handler wants written, after the audit row is stored.
type result struct {
	status    int
	body      any
	reason    string
	accountID *int64
}

func failure(status int, code, title, detail string) result {
	return result{status: status, reason: title, body: errorEnvelope{Errors: []cdsError{{Code: code, Title: title, Detail: detail}}}}
}

// cds wraps a data endpoint with, in order: x-v negotiation, recipient token
// verification, the consent checks (stored status, expiry, scope), the handler
// (which enforces the account selection) and the audit write. Every request that
// reaches the consent check is audited, and a successful response is withheld if
// its audit row cannot be stored.
func (s *Server) cds(scope, endpoint string, h func(*http.Request, grant) result) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		// x-fapi-interaction-id is echoed (or generated) on every response, errors included.
		interaction := r.Header.Get("x-fapi-interaction-id")
		if !domain.ValidID(interaction) {
			interaction = uuid.NewString()
		}
		w.Header().Set("x-fapi-interaction-id", interaction)
		parent := r.Context()
		// Bound the upstream calls; the audit write below still uses the parent context.
		ctx, cancel := context.WithTimeout(parent, upstreamTimeout)
		defer cancel()
		r = r.WithContext(ctx)
		version, bad := negotiateVersion(r)
		if bad != nil {
			s.write(w, version, *bad)
			return
		}
		claims, err := auth.Recipient(r, s.Config.TokenSecret, s.now())
		if err != nil {
			w.Header().Set("WWW-Authenticate", `Bearer error="invalid_token"`)
			s.write(w, version, failure(http.StatusUnauthorized, errInvalidToken, "Invalid Access Token", "a valid recipient access token is required"))
			return
		}
		g, res := s.authorize(r, claims, scope)
		if res == nil {
			out := h(r, g)
			res = &out
		}
		if g.consent.ID != "" {
			outcome := domain.OutcomeDenied
			if res.status == http.StatusOK {
				outcome = domain.OutcomeGranted
			}
			cdsRequests.WithLabelValues(endpoint, outcome).Inc()
			entry := domain.AccessEntry{
				ConsentID: g.consent.ID, RecipientID: g.recipient.ID, CustomerID: g.consent.CustomerID,
				Endpoint: r.URL.Path, AccountID: res.accountID, Outcome: outcome, Reason: res.reason,
				StatusCode: res.status, AccessedAt: s.now(),
			}
			if err := s.Repo.RecordAccess(parent, entry); err != nil {
				log.Println("openbanking: audit write failed, withholding response:", err)
				s.write(w, version, failure(http.StatusInternalServerError, errUnexpected, "Unexpected Error", "the request could not be completed"))
				return
			}
		}
		s.write(w, version, *res)
	}
}

func (s *Server) write(w http.ResponseWriter, version int, res result) {
	w.Header().Set("x-v", strconv.Itoa(version))
	writeJSON(w, res.status, res.body)
}

// negotiateVersion implements x-v / x-min-v for a service that only has v1.
func negotiateVersion(r *http.Request) (int, *result) {
	version := supportedVersion
	if raw := r.Header.Get("x-v"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v < 1 {
			res := failure(http.StatusBadRequest, errInvalidVersion, "Invalid Version", "x-v must be a positive integer")
			return supportedVersion, &res
		}
		if v > supportedVersion {
			res := failure(http.StatusNotAcceptable, errUnsupportedVer, "Unsupported Version", "only x-v: 1 is supported")
			return supportedVersion, &res
		}
		version = v
	}
	if raw := r.Header.Get("x-min-v"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v < 1 {
			res := failure(http.StatusBadRequest, errInvalidVersion, "Invalid Version", "x-min-v must be a positive integer")
			return supportedVersion, &res
		}
		if v > supportedVersion {
			res := failure(http.StatusNotAcceptable, errUnsupportedVer, "Unsupported Version", "x-min-v exceeds the supported version")
			return supportedVersion, &res
		}
	}
	return version, nil
}

// authorize loads the consent named in the token and checks it on every call:
// the recipient must match, be active, and the consent must be ACTIVE and
// unexpired right now and carry the endpoint's scope. Nothing is cached, so a
// revocation applies to the very next request.
func (s *Server) authorize(r *http.Request, claims auth.RecipientClaims, scope string) (grant, *result) {
	deny := func(g grant, status int, code, title, detail string) (grant, *result) {
		res := failure(status, code, title, detail)
		return g, &res
	}
	consent, err := s.Repo.Consent(r.Context(), claims.ConsentID)
	if !domain.ValidID(claims.ConsentID) || errors.Is(err, domain.ErrNotFound) {
		return deny(grant{}, http.StatusForbidden, errInvalidConsent, "Invalid Consent Arrangement", "the consent arrangement does not exist")
	}
	if err != nil {
		log.Println("openbanking: consent lookup:", err)
		return deny(grant{}, http.StatusInternalServerError, errUnexpected, "Unexpected Error", "the request could not be completed")
	}
	rec, err := s.Repo.RecipientByID(r.Context(), consent.RecipientID)
	if err != nil {
		log.Println("openbanking: recipient lookup:", err)
		return deny(grant{}, http.StatusInternalServerError, errUnexpected, "Unexpected Error", "the request could not be completed")
	}
	g := grant{consent: consent, recipient: rec}
	switch {
	case rec.ClientID != claims.ClientID || !rec.Active:
		return deny(g, http.StatusForbidden, errInvalidConsent, "Invalid Consent Arrangement", "the token does not belong to this consent arrangement")
	case rec.MTLSThumbprint != "" && claims.CertThumbprint != rec.MTLSThumbprint:
		return deny(g, http.StatusForbidden, errInvalidConsent, "Invalid Consent Arrangement", "the token is not bound to the recipient's certificate")
	case claims.CertThumbprint != "" && presentedThumbprint(r) != claims.CertThumbprint:
		// A certificate-bound token is useless without the same client certificate.
		return deny(g, http.StatusUnauthorized, errInvalidToken, "Invalid Access Token", "the token is bound to a client certificate that was not presented")
	case consent.EffectiveStatus(s.now()) == domain.StatusRevoked:
		return deny(g, http.StatusForbidden, errRevokedConsent, "Revoked Consent Arrangement", "the customer has revoked this consent arrangement")
	case consent.EffectiveStatus(s.now()) == domain.StatusExpired:
		return deny(g, http.StatusForbidden, errExpiredConsent, "Expired Consent Arrangement", "the sharing period of this consent arrangement has ended")
	case !consent.HasScope(scope):
		return deny(g, http.StatusForbidden, errInsufficient, "Insufficient Scope", "the consent does not include scope "+scope)
	}
	return g, nil
}

// presentedThumbprint is the x5t#S256 of the verified client certificate on the
// connection, or "". It is empty behind a TLS-terminating proxy, so certificate-bound
// tokens only work when this service terminates TLS itself.
func presentedThumbprint(r *http.Request) string {
	if r.TLS == nil || len(r.TLS.VerifiedChains) == 0 || len(r.TLS.PeerCertificates) == 0 {
		return ""
	}
	return auth.Thumbprint(r.TLS.PeerCertificates[0].Raw)
}

// pageParams parses the CDR page and page-size query parameters (page is 1-based).
func pageParams(r *http.Request) (page, size int, bad *result) {
	page, size = 1, defaultPageSize
	q := r.URL.Query()
	if raw := q.Get("page"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v < 1 {
			res := failure(http.StatusBadRequest, errInvalidPage, "Invalid Page", "page must be a positive integer")
			return 0, 0, &res
		}
		page = v
	}
	if raw := q.Get("page-size"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v < 1 || v > maxPageSize {
			res := failure(http.StatusBadRequest, errInvalidPageSize, "Invalid Page Size", "page-size must be between 1 and "+strconv.Itoa(maxPageSize))
			return 0, 0, &res
		}
		size = v
	}
	// The offset must stay representable upstream (a Java int).
	if page-1 > math.MaxInt32/size { // division form: the product could overflow
		res := failure(http.StatusUnprocessableEntity, errInvalidPage, "Invalid Page", "page is out of range")
		return 0, 0, &res
	}
	return page, size, nil
}

func totalPages(records, size int) int { return (records + size - 1) / size }

// pageOutOfRange reports whether page is beyond the last page. The first page of
// an empty result is valid.
func pageOutOfRange(page, pages int) *result {
	if page > max(pages, 1) {
		res := failure(http.StatusUnprocessableEntity, errInvalidPage, "Invalid Page", "page exceeds the total number of pages")
		return &res
	}
	return nil
}

func (s *Server) buildEnvelope(r *http.Request, data any, page, size, records int) envelope {
	pages := totalPages(records, size)
	link := func(p int) string {
		q := cloneQuery(r.URL.Query())
		q.Set("page", strconv.Itoa(p))
		q.Set("page-size", strconv.Itoa(size))
		return s.baseURL() + r.URL.Path + "?" + q.Encode()
	}
	ptr := func(p int) *string { v := link(p); return &v }
	l := links{Self: link(page)}
	if pages > 0 {
		l.First, l.Last = ptr(1), ptr(pages)
	}
	if page > 1 && pages > 0 {
		l.Prev = ptr(min(page-1, pages))
	}
	if page < pages {
		l.Next = ptr(page + 1)
	}
	return envelope{Data: data, Links: l, Meta: meta{TotalRecords: records, TotalPages: pages}}
}

func cloneQuery(q url.Values) url.Values {
	out := make(url.Values, len(q))
	for k, v := range q {
		out[k] = slices.Clone(v)
	}
	return out
}

// baseURL prefixes pagination links with OPENBANKING_PUBLIC_URL. When it is unset
// the links are relative: the Host header is client-controlled and is never echoed.
func (s *Server) baseURL() string {
	return strings.TrimRight(s.Config.PublicURL, "/")
}

type cdsAccount struct {
	AccountID       string `json:"accountId"`
	DisplayName     string `json:"displayName"`
	MaskedNumber    string `json:"maskedNumber"`
	ProductCategory string `json:"productCategory"`
	ProductName     string `json:"productName"`
	OpenStatus      string `json:"openStatus"`
	IsOwned         bool   `json:"isOwned"`
	CreationDate    string `json:"creationDate,omitempty"`
}

func toCDSAccount(a bank.Account) cdsAccount {
	last4 := ""
	if n := a.AccountNumber; len(n) >= 4 {
		last4 = n[len(n)-4:]
	}
	masked := "xxxx"
	if last4 != "" {
		masked += last4
	}
	category := "TRANS_AND_SAVINGS_ACCOUNTS"
	if strings.EqualFold(a.AccountType, "CREDIT") {
		category = "CRED_AND_CHRG_CARDS"
	}
	name := ""
	if a.AccountType != "" {
		name = strings.ToUpper(a.AccountType[:1]) + strings.ToLower(a.AccountType[1:])
	}
	// Two accounts of the same type must not share a display name.
	display := name
	switch {
	case name != "" && last4 != "":
		display = name + " " + last4
	case name != "":
		display = name + " account"
	case last4 != "":
		display = last4
	default:
		// displayName is required; never send it empty.
		display = "Account"
	}
	open := "OPEN"
	if strings.EqualFold(a.Status, "CLOSED") {
		open = "CLOSED"
	}
	opened := ""
	if created := a.Opened(); !created.IsZero() {
		opened = created.Format("2006-01-02")
	}
	return cdsAccount{
		AccountID: strconv.FormatInt(a.ID, 10), DisplayName: display, MaskedNumber: masked,
		ProductCategory: category, ProductName: name, OpenStatus: open, IsOwned: true, CreationDate: opened,
	}
}

func (s *Server) consentedAccounts(r *http.Request, g grant) ([]bank.Account, *result) {
	all, err := s.Bank.Accounts(r.Context(), g.consent.CustomerID, g.recipient.ClientID)
	if err != nil {
		log.Println("openbanking: accounts:", err)
		res := failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "account data is temporarily unavailable")
		return nil, &res
	}
	// Account selection: only accounts the customer chose are ever visible.
	var shared []bank.Account
	for _, a := range all {
		if g.consent.HasAccount(a.ID) {
			shared = append(shared, a)
		}
	}
	slices.SortFunc(shared, func(a, b bank.Account) int { return cmp.Compare(a.ID, b.ID) })
	return shared, nil
}

func (s *Server) listAccounts(r *http.Request, g grant) result {
	page, size, bad := pageParams(r)
	if bad != nil {
		return *bad
	}
	shared, bad := s.consentedAccounts(r, g)
	if bad != nil {
		return *bad
	}
	if bad := pageOutOfRange(page, totalPages(len(shared), size)); bad != nil {
		return *bad
	}
	start := min((page-1)*size, len(shared))
	end := min(start+size, len(shared))
	items := make([]cdsAccount, 0, end-start)
	for _, a := range shared[start:end] {
		items = append(items, toCDSAccount(a))
	}
	return result{status: http.StatusOK, body: s.buildEnvelope(r, map[string]any{"accounts": items}, page, size, len(shared))}
}

type cdsBalance struct {
	AccountID        string `json:"accountId"`
	Currency         string `json:"currency"`
	CurrentBalance   string `json:"currentBalance"`
	AvailableBalance string `json:"availableBalance"`
	HeldAmount       string `json:"heldAmount"`
	AsOf             string `json:"asOf"`
}

func toCDSBalance(accountID int64, b bank.Balance) cdsBalance {
	return cdsBalance{
		AccountID: strconv.FormatInt(accountID, 10), Currency: b.Currency,
		CurrentBalance: b.Posted, AvailableBalance: b.Available, HeldAmount: b.Held,
		AsOf: b.AsOf.UTC().Format(time.RFC3339),
	}
}

func (s *Server) listBalances(r *http.Request, g grant) result {
	page, size, bad := pageParams(r)
	if bad != nil {
		return *bad
	}
	shared, bad := s.consentedAccounts(r, g)
	if bad != nil {
		return *bad
	}
	if bad := pageOutOfRange(page, totalPages(len(shared), size)); bad != nil {
		return *bad
	}
	start := min((page-1)*size, len(shared))
	end := min(start+size, len(shared))
	items := make([]cdsBalance, 0, end-start)
	for _, a := range shared[start:end] {
		balance, err := s.Bank.Balance(r.Context(), g.consent.CustomerID, g.recipient.ClientID, a.ID)
		if err != nil {
			log.Println("openbanking: balance:", err)
			return failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "balance data is temporarily unavailable")
		}
		items = append(items, toCDSBalance(a.ID, balance))
	}
	return result{status: http.StatusOK, body: s.buildEnvelope(r, map[string]any{"balances": items}, page, size, len(shared))}
}

func (s *Server) getBalance(r *http.Request, g grant) result {
	accountID, err := strconv.ParseInt(r.PathValue("accountId"), 10, 64)
	if err != nil || !g.consent.HasAccount(accountID) {
		res := failure(http.StatusNotFound, errInvalidAccount, "Invalid Banking Account", "the account is not part of this consent arrangement")
		if err == nil {
			res.accountID = &accountID
		}
		return res
	}
	balance, err := s.Bank.Balance(r.Context(), g.consent.CustomerID, g.recipient.ClientID, accountID)
	if errors.Is(err, bank.ErrNotFound) {
		// The account is in the consent but no longer the customer's at the bank.
		res := failure(http.StatusNotFound, errInvalidAccount, "Invalid Banking Account", "the account is not part of this consent arrangement")
		res.accountID = &accountID
		return res
	}
	if err != nil {
		log.Println("openbanking: balance:", err)
		res := failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "balance data is temporarily unavailable")
		res.accountID = &accountID
		return res
	}
	self := s.baseURL() + r.URL.Path
	if r.URL.RawQuery != "" {
		self += "?" + r.URL.RawQuery
	}
	return result{
		status: http.StatusOK, accountID: &accountID,
		body: envelope{Data: toCDSBalance(accountID, balance), Links: links{Self: self}, Meta: meta{TotalRecords: 1, TotalPages: 1}},
	}
}

type cdsTransaction struct {
	AccountID         string `json:"accountId"`
	TransactionID     string `json:"transactionId"`
	IsDetailAvailable bool   `json:"isDetailAvailable"`
	Type              string `json:"type"`
	Status            string `json:"status"`
	Description       string `json:"description"`
	PostingDateTime   string `json:"postingDateTime"`
	ValueDateTime     string `json:"valueDateTime"`
	Amount            string `json:"amount"`
	Currency          string `json:"currency,omitempty"`
	Reference         string `json:"reference"`
	FxRate            string `json:"fxRate,omitempty"`
	FxSourceCurrency  string `json:"fxSourceCurrency,omitempty"`
	FxTargetCurrency  string `json:"fxTargetCurrency,omitempty"`
}

// errNotPosted marks a transaction that did not affect the account (failed or
// cancelled). The CDR status enum is only PENDING and POSTED, so those rows
// are left out of the banking feed rather than reported as posted.
var errNotPosted = errors.New("transaction did not post")

// cdsStatus maps the bank status onto the CDR BankingTransaction status.
// An empty status is treated as posted so older rows without a status still appear.
func cdsStatus(status string) (string, bool) {
	switch strings.ToUpper(strings.TrimSpace(status)) {
	case "", "COMPLETED":
		return "POSTED", true
	case "PENDING", "HELD":
		return "PENDING", true
	default:
		return "", false
	}
}

// toCDSTransaction expresses a transaction from one account's point of view:
// debits carry a negative amount, as in the CDR. The amount is parsed exactly
// (the upstream Double may be written as 1.0E7) and written with two decimals.
// A cross-currency credit uses the converted amount.
func toCDSTransaction(accountID int64, t bank.Transaction) (cdsTransaction, error) {
	text, currency, err := accountAmount(accountID, t)
	if err != nil {
		return cdsTransaction{}, err
	}
	debit := strings.HasPrefix(text, "-")
	status, posted := cdsStatus(t.Status)
	if !posted {
		return cdsTransaction{}, errNotPosted
	}
	kind, description := "OTHER", "Deposit"
	switch strings.ToUpper(t.Type) {
	case "TRANSFER":
		kind, description = "TRANSFER_INCOMING", "Transfer"
		if debit {
			kind = "TRANSFER_OUTGOING"
		}
	case "WITHDRAWAL":
		kind, description = "PAYMENT", "Withdrawal"
	}
	if strings.TrimSpace(t.Description) != "" {
		description = t.Description
	}
	format := func(ts time.Time) string {
		if ts.IsZero() {
			return ""
		}
		return ts.Format(time.RFC3339)
	}
	rate := ""
	if strings.TrimSpace(t.FxQuoteID) != "" || strings.TrimSpace(t.FxRate) != "" {
		rate, err = canonicalRate(t.FxRate)
		if err != nil {
			return cdsTransaction{}, err
		}
	}
	return cdsTransaction{
		AccountID: strconv.FormatInt(accountID, 10), TransactionID: strconv.FormatInt(t.ID, 10),
		IsDetailAvailable: true, Type: kind, Status: status, Description: description,
		PostingDateTime: format(t.Processed()), ValueDateTime: format(t.Created()), Amount: text,
		Currency: currency, Reference: strings.TrimSpace(t.FxQuoteID),
		FxRate: rate, FxSourceCurrency: strings.TrimSpace(t.FxSourceCurrency), FxTargetCurrency: strings.TrimSpace(t.FxTargetCurrency),
	}, nil
}

// accountAmount is the movement on accountID. A cross-currency credit is the
// converted amount in the destination currency, not the debit leg.
func accountAmount(accountID int64, t bank.Transaction) (string, string, error) {
	source := t.FromAccountID != nil && *t.FromAccountID == accountID
	destination := t.ToAccountID != nil && *t.ToAccountID == accountID
	if destination && !source && strings.TrimSpace(t.FxConvertedAmount.String()) != "" {
		converted, err := t.AmountRatOf(t.FxConvertedAmount)
		if err != nil {
			return "", "", err
		}
		converted.Abs(converted)
		return converted.FloatString(2), strings.TrimSpace(t.FxTargetCurrency), nil
	}
	if destination && !source && (strings.TrimSpace(t.FxQuoteID) != "" || strings.TrimSpace(t.FxRate) != "") {
		return "", "", fmt.Errorf("%w: fx transfer %d has no converted amount", bank.ErrUpstream, t.ID)
	}
	amount, err := t.AmountRat()
	if err != nil {
		return "", "", err
	}
	amount.Abs(amount)
	text := amount.FloatString(2)
	currency := ""
	if source && (strings.TrimSpace(t.FxQuoteID) != "" || strings.TrimSpace(t.FxRate) != "") {
		currency = strings.TrimSpace(t.FxSourceCurrency)
	}
	if source && amount.Sign() != 0 {
		text = "-" + text
	}
	return text, currency, nil
}

func canonicalRate(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return "", fmt.Errorf("%w: fx transfer has no rate", bank.ErrUpstream)
	}
	rate, ok := new(big.Rat).SetString(raw)
	if !ok || rate.Sign() <= 0 || strings.ContainsAny(raw, "eE+") {
		return "", fmt.Errorf("%w: invalid fx rate %q", bank.ErrUpstream, raw)
	}
	scale := 0
	if dot := strings.IndexByte(raw, '.'); dot >= 0 {
		scale = len(raw) - dot - 1
	}
	return rate.FloatString(scale), nil
}

func (s *Server) listTransactions(r *http.Request, g grant) result {
	accountID, err := strconv.ParseInt(r.PathValue("accountId"), 10, 64)
	// An unparseable id and an account outside the consent are indistinguishable.
	if err != nil || !g.consent.HasAccount(accountID) {
		res := failure(http.StatusNotFound, errInvalidAccount, "Invalid Banking Account", "the account is not part of this consent arrangement")
		if err == nil {
			res.accountID = &accountID
		}
		return res
	}
	res := s.transactionsFor(r, g, accountID)
	res.accountID = &accountID
	return res
}

func (s *Server) getTransaction(r *http.Request, g grant) result {
	accountID, err := strconv.ParseInt(r.PathValue("accountId"), 10, 64)
	transactionID, txErr := strconv.ParseInt(r.PathValue("transactionId"), 10, 64)
	if err != nil || txErr != nil || transactionID < 1 || !g.consent.HasAccount(accountID) {
		res := failure(http.StatusNotFound, errInvalidAccount, "Invalid Banking Account", "the transaction is not part of this consent arrangement")
		if err == nil && g.consent.HasAccount(accountID) {
			res.accountID = &accountID
		}
		return res
	}
	item, err := s.Bank.Transaction(r.Context(), g.consent.CustomerID, g.recipient.ClientID, transactionID)
	if errors.Is(err, bank.ErrNotFound) || (err == nil && !sharedOnAccount(accountID, item)) {
		res := failure(http.StatusNotFound, errInvalidAccount, "Invalid Banking Account", "the transaction is not part of this consent arrangement")
		res.accountID = &accountID
		return res
	}
	if err != nil {
		log.Println("openbanking: transaction:", err)
		res := failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "transaction data is temporarily unavailable")
		res.accountID = &accountID
		return res
	}
	body, err := toCDSTransaction(accountID, item)
	if err != nil {
		log.Println("openbanking: transaction mapping:", err)
		res := failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "transaction data is temporarily unavailable")
		res.accountID = &accountID
		return res
	}
	self := s.baseURL() + r.URL.Path
	if r.URL.RawQuery != "" {
		self += "?" + r.URL.RawQuery
	}
	return result{
		status: http.StatusOK, accountID: &accountID,
		body: envelope{Data: body, Links: links{Self: self}, Meta: meta{TotalRecords: 1, TotalPages: 1}},
	}
}

// sharedOnAccount reports whether the transaction is one the banking feed lists for
// the account: it touches the account and is completed, pending or held.
func sharedOnAccount(accountID int64, t bank.Transaction) bool {
	if _, shared := cdsStatus(t.Status); !shared {
		return false
	}
	onFrom := t.FromAccountID != nil && *t.FromAccountID == accountID
	onTo := t.ToAccountID != nil && *t.ToAccountID == accountID
	return onFrom || onTo
}

func (s *Server) transactionsFor(r *http.Request, g grant, accountID int64) result {
	page, size, bad := pageParams(r)
	if bad != nil {
		return *bad
	}
	// CDR defaults: newest-time is now and oldest-time is 90 days before newest-time.
	newest := s.now()
	q := r.URL.Query()
	if raw := q.Get("newest-time"); raw != "" {
		t, err := time.Parse(time.RFC3339, raw)
		if err != nil {
			return failure(http.StatusBadRequest, errInvalidDateTime, "Invalid DateTime", "newest-time must be an RFC 3339 date-time")
		}
		newest = t.UTC()
	}
	oldest := newest.AddDate(0, 0, -90)
	if raw := q.Get("oldest-time"); raw != "" {
		t, err := time.Parse(time.RFC3339, raw)
		if err != nil {
			return failure(http.StatusBadRequest, errInvalidDateTime, "Invalid DateTime", "oldest-time must be an RFC 3339 date-time")
		}
		oldest = t.UTC()
	}
	if oldest.After(newest) {
		return failure(http.StatusBadRequest, errInvalidDateTime, "Invalid DateTime", "oldest-time must not be after newest-time")
	}
	txs, err := s.Bank.Transactions(r.Context(), g.consent.CustomerID, g.recipient.ClientID,
		bank.TxQuery{AccountID: accountID, Oldest: &oldest, Newest: &newest, Offset: (page - 1) * size, Limit: size})
	if err != nil {
		log.Println("openbanking: transactions:", err)
		return failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "transaction data is temporarily unavailable")
	}
	if bad := pageOutOfRange(page, totalPages(txs.TotalElements, size)); bad != nil {
		return *bad
	}
	items := make([]cdsTransaction, 0, len(txs.Items))
	for _, t := range txs.Items {
		item, err := toCDSTransaction(accountID, t)
		if errors.Is(err, errNotPosted) {
			continue
		}
		if err != nil {
			log.Println("openbanking: transaction mapping:", err)
			return failure(http.StatusServiceUnavailable, errUnavailable, "Resource Unavailable", "transaction data is temporarily unavailable")
		}
		items = append(items, item)
	}
	return resultOK(s.buildEnvelope(r, map[string]any{"transactions": items}, page, size, txs.TotalElements))
}

func resultOK(body any) result { return result{status: http.StatusOK, body: body} }
