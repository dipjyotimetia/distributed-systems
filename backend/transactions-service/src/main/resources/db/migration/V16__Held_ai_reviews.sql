-- Advisory review attached by the held-transfer review agent (ai-worker). One row per held transaction,
-- replaced on re-review. It never changes the transaction: release and reject stay with the operator.
CREATE TABLE transactions_service.held_ai_reviews (
    transaction_id BIGINT PRIMARY KEY REFERENCES transactions_service.transactions (id) ON DELETE CASCADE,
    risk_level VARCHAR(8) NOT NULL,
    recommendation VARCHAR(8) NOT NULL,
    summary VARCHAR(2000) NOT NULL,
    indicators JSONB NOT NULL DEFAULT '[]'::jsonb,
    model VARCHAR(100),
    prompt_version VARCHAR(50),
    workflow_id VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_held_ai_reviews_risk CHECK (risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT chk_held_ai_reviews_recommendation CHECK (recommendation IN ('RELEASE', 'REJECT', 'ESCALATE'))
);
