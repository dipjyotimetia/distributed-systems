-- Validates the CHECKs that V13 added NOT VALID, in its own transaction (see V9 for why).
ALTER TABLE accounts_service.accounts VALIDATE CONSTRAINT chk_credit_limit;
ALTER TABLE accounts_service.accounts VALIDATE CONSTRAINT chk_balance_non_negative;
ALTER TABLE accounts_service.journal_lines VALIDATE CONSTRAINT journal_line_gl_code;
ALTER TABLE accounts_service.journal_lines VALIDATE CONSTRAINT journal_line_customer_leg;
