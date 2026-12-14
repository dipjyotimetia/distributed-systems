ALTER TABLE accounts_service.accounts
    ADD COLUMN nickname VARCHAR(40);

ALTER TABLE accounts_service.accounts
    ADD CONSTRAINT chk_account_nickname CHECK (
        nickname IS NULL
        OR (char_length(nickname) BETWEEN 1 AND 40 AND nickname = btrim(nickname))
    );
