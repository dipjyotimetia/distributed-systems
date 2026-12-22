package journey

// Uncalled explains every contract operation that no journey calls itself. The bank's own services
// make these calls while they handle the journeys listed, so their effect is still checked.
// A test fails when a contract has an operation that is neither called nor listed here.
var Uncalled = map[string]struct {
	Journeys []string
	Why      string
}{
	"transactions.putHeldAiReview": {[]string{"held-transfer"},
		"only the AI worker may write a review; it does so after the held event, and the journey reads the result"},
	"ledger.v1.AccountLedger/ApplyMovement":           {[]string{"money", "payees"}, "transactions-service posts each transaction"},
	"ledger.v1.AccountLedger/ApplyOutboundAud":        {[]string{"outbound-payments"}, "payments-worker posts settled payments"},
	"ledger.v1.AccountLedger/GetAccount":              {[]string{"money", "cards"}, "callers check the account before posting"},
	"ledger.v1.AccountLedger/ResolveAccount":          {[]string{"payees"}, "transactions-service finds a payee by BSB and number"},
	"ledger.v1.AccountLedger/Reserve":                 {[]string{"ledger-movement", "cards", "outbound-payments"}, "exact movements reserve first"},
	"ledger.v1.AccountLedger/Post":                    {[]string{"ledger-movement", "cards", "outbound-payments"}, "exact movements post the reservation"},
	"ledger.v1.AccountLedger/Release":                 {[]string{"outbound-payments"}, "payments-worker releases a rejected payment's hold"},
	"fraud.v1.FraudChecker/CheckTransaction":          {[]string{"money", "cards", "held-transfer"}, "each movement is scored"},
	"transactions.v1.TransactionQuery/GetTransaction": {[]string{"disputes"}, "disputes-service reads the disputed transfer"},
	"disputes.research.v1.DisputeResearch/GetContext": {[]string{"dispute-review"}, "the AI worker reads the case"},
	"disputes.research.v1.DisputeResearch/SaveDraft":  {[]string{"dispute-review"}, "the AI worker saves its draft"},
}
