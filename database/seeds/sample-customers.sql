-- Sample customers with six months of history, for demos on a local stack. Opt in, never applied by a service.
-- Run it with scripts/demo/sample-customers.sh once every service has migrated its schema. Needs a superuser,
-- because it writes to each service's own schema.
--
-- Dates count back from today. Everything is written the way the services write it: each movement has a posting on
-- each account, one balanced journal entry and, where the customer would see one, a transaction. The last block
-- checks that balances, postings and journals agree and rolls everything back when they do not.
--
-- The password of all three customers is public (Kookaburra7), so never run this against a shared environment.
-- People, businesses and account numbers are invented.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL TIME ZONE 'Australia/Sydney';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM user_service.users WHERE username IN ('mia.nguyen', 'priya.sharma', 'jack.oconnor')) THEN
        RAISE EXCEPTION 'The sample customers are already here';
    END IF;
END $$;

DO $$ BEGIN PERFORM setseed(0.42); END $$;

CREATE TEMP TABLE sample_settings ON COMMIT DROP AS
SELECT (date_trunc('month', now()) - interval '6 months')::date AS first_day,
       COALESCE(NULLIF(:'bsb', ''), '999001') AS bsb;

-- ---------------------------------------------------------------------------------------------------------------
-- People
-- ---------------------------------------------------------------------------------------------------------------
INSERT INTO user_service.users (username, email, password_hash, roles, created_at, updated_at, legal_name, phone,
                                address_line1, locality, region, postal_code, country)
SELECT person.username, person.username || '@example.com',
       '$2a$11$czRULHiY32nF5PR3P1Q/w.h7liMrWsN9WEhNJ5eCbsZmOsfpgPMIS', 'USER',
       first_day + time '09:00', first_day + time '09:00', person.name, person.phone, person.street, person.suburb,
       person.state, person.postcode, 'AU'
FROM sample_settings, (VALUES
    (1, 'mia.nguyen',   'Mia Nguyen',    '+61400000101', '12 Example Street', 'Carlton',     'VIC', '3053'),
    (2, 'priya.sharma', 'Priya Sharma',  '+61400000102', '8 Sample Road',     'Brunswick',   'VIC', '3056'),
    (3, 'jack.oconnor', 'Jack O''Connor', '+61400000103', '45 Placeholder Avenue', 'Newtown', 'NSW', '2042')
) AS person(position, username, name, phone, street, suburb, state, postcode)
ORDER BY position;

-- Mia and Priya have passed their identity check. Jack has not started his, so he cannot get a card yet.
INSERT INTO kyc.cases (id, customer_id, full_name, document_reference, status, created_at)
SELECT gen_random_uuid(), id, legal_name, 'PA' || (1000000 + id), 'APPROVED', created_at + interval '20 minutes'
FROM user_service.users WHERE username IN ('mia.nguyen', 'priya.sharma');

-- ---------------------------------------------------------------------------------------------------------------
-- Accounts. Balances start at zero and are moved by the events below.
-- ---------------------------------------------------------------------------------------------------------------
CREATE TEMP TABLE sample_accounts (code TEXT PRIMARY KEY, id BIGINT, user_id BIGINT, owner TEXT, number TEXT) ON COMMIT DROP;
WITH opened AS (
    INSERT INTO accounts_service.accounts
        (user_id, account_number, balance, account_type, nickname, status, currency, credit_limit, created_at, updated_at)
    SELECT u.id, a.number, 0, a.type, a.nickname, 'ACTIVE', 'AUD', a.credit_limit,
           s.first_day + time '09:30', s.first_day + time '09:30'
    FROM sample_settings s, (VALUES
        ('mia.nguyen',   '300100201', 'CHECKING', NULL,         NULL::numeric),
        ('mia.nguyen',   '300100202', 'SAVINGS',  'Kyoto trip', NULL),
        ('mia.nguyen',   '300100203', 'CREDIT',   NULL,         4000),
        ('priya.sharma', '300100204', 'CHECKING', NULL,         NULL),
        ('priya.sharma', '300100205', 'SAVINGS',  'House deposit', NULL),
        ('jack.oconnor', '300100206', 'CHECKING', 'Work',       NULL)
    ) AS a(username, number, type, nickname, credit_limit) JOIN user_service.users u ON u.username = a.username
    RETURNING id, user_id, account_number)
INSERT INTO sample_accounts
SELECT CASE account_number WHEN '300100201' THEN 'mia' WHEN '300100202' THEN 'mia_savings' WHEN '300100203' THEN 'mia_card'
           WHEN '300100204' THEN 'priya' WHEN '300100205' THEN 'priya_savings' ELSE 'jack' END,
       opened.id, user_id, u.legal_name, account_number
FROM opened JOIN user_service.users u ON u.id = user_id;

INSERT INTO accounts_service.credit_card_terms (account_id, annual_rate)
SELECT id, 0.1999 FROM sample_accounts WHERE code = 'mia_card';

-- Statements reach back to the first posting the bank has. No account in this database is older than these.
UPDATE accounts_service.posting_coverage SET starts_at = LEAST(starts_at, (SELECT first_day FROM sample_settings)::timestamptz);

-- ---------------------------------------------------------------------------------------------------------------
-- What happens, in order
--   PAY_IN    money arrives from outside            SHOP     a debit purchase
--   PAY       a payment to a payee outside Apex     PAY_APEX a payment to another Apex customer
--   TRANSFER  between the customer's own accounts   CARD     a credit card purchase
--   OPENING, INTEREST, CARD_STATEMENT, CARD_REPAY
-- ---------------------------------------------------------------------------------------------------------------
CREATE TEMP TABLE sample_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY, happens_at TIMESTAMPTZ NOT NULL, kind TEXT NOT NULL,
    source TEXT, target TEXT, amount NUMERIC(19,2), party TEXT, reference TEXT, mcc TEXT, category TEXT,
    rail TEXT, destination TEXT
) ON COMMIT DROP;

CREATE TEMP VIEW sample_days AS
SELECT day::date AS day, EXTRACT(ISODOW FROM day)::int AS dow, EXTRACT(DAY FROM day)::int AS dom,
       (day::date - (SELECT first_day FROM sample_settings)) AS n
FROM generate_series((SELECT first_day FROM sample_settings), CURRENT_DATE, interval '1 day') AS day;

INSERT INTO sample_events (happens_at, kind, target, amount)
SELECT first_day + time '09:30', 'OPENING', code, amount FROM sample_settings,
    (VALUES ('mia', 3850.00), ('mia_savings', 8000.00), ('priya', 4210.40), ('priya_savings', 9500.00), ('jack', 2675.15)) AS o(code, amount);

-- Pay days: Mia every second Thursday, Priya on the 15th, Jack when a customer pays an invoice.
INSERT INTO sample_events (happens_at, kind, target, amount, party, reference, category)
SELECT day + time '06:10', 'PAY_IN', 'mia', 2874.60, 'Harbour Design Co', 'Salary Harbour Design Co', 'INCOME' FROM sample_days WHERE dow = 4 AND n % 14 < 7
UNION ALL SELECT day + time '06:10', 'PAY_IN', 'priya', 5932.00, 'Northside Health', 'Salary Northside Health', 'INCOME' FROM sample_days WHERE dom = 15
UNION ALL SELECT day + time '14:20', 'PAY_IN', 'jack', 1180 + (n * 37) % 640, 'Harbour Property Trust', 'Invoice ' || 2040 + n, 'INCOME' FROM sample_days WHERE dow = 5;

-- Rent and bills
INSERT INTO sample_events (happens_at, kind, source, amount, party, reference, mcc, category, rail, destination)
SELECT day + time '08:00', 'PAY', 'mia', 1950.00, 'Carlton Property Group', 'Rent 4/12 Example St', NULL, 'OTHER', 'ACCOUNT', '999-123 104455667' FROM sample_days WHERE dom = 2
UNION ALL SELECT day + time '08:00', 'PAY', 'priya', 2100.00, 'Merri Creek Rentals', 'Rent', NULL, 'OTHER', 'ACCOUNT', '999-123 220011889' FROM sample_days WHERE dom = 2
UNION ALL SELECT day + time '08:00', 'PAY', 'jack', 520.00, 'King Street Lettings', 'Rent', NULL, 'OTHER', 'ACCOUNT', '999-123 330077142' FROM sample_days WHERE dow = 1
UNION ALL SELECT day + time '09:40', 'PAY', 'jack', 330 + (n * 13) % 120, 'Enmore Electrical Wholesale', 'Account ' || 700 + n, NULL, 'OTHER', 'ACCOUNT', '999-123 330088901' FROM sample_days WHERE dow = 2
UNION ALL SELECT day + time '19:15', 'PAY', 'mia', 96.40 + (n * 7) % 50, 'Southern Light Energy', NULL, '4900', 'UTILITIES', 'BPAY', 'Biller 104521 Ref 1234566' FROM sample_days WHERE dom = 12
UNION ALL SELECT day + time '19:20', 'PAY', 'mia', 45.00, 'Wattle Telecom', NULL, '4814', 'UTILITIES', 'BPAY', 'Biller 127746 Ref 8800120' FROM sample_days WHERE dom = 18
UNION ALL SELECT day + time '20:05', 'PAY', 'priya', 168.90, 'Coastline Health Fund', NULL, '6300', 'INSURANCE', 'BPAY', 'Biller 152667 Ref 4417721' FROM sample_days WHERE dom = 16
UNION ALL SELECT day + time '20:10', 'PAY', 'jack', 74.00, 'Motorway Tolls Direct', NULL, '4784', 'TRANSPORT', 'BPAY', 'Biller 160934 Ref 5550017' FROM sample_days WHERE dom = 9;

-- Between Apex customers: Priya pays Mia back for power, Jack for concert tickets, and Mia pays Jack for an electrician's visit.
INSERT INTO sample_events (happens_at, kind, source, target, amount, reference)
SELECT day + time '18:42', 'PAY_APEX', 'priya', 'mia', 62.50, 'Power and internet' FROM sample_days WHERE dom = 13
UNION ALL SELECT day + time '12:15', 'PAY_APEX', 'jack', 'mia', 89.90, 'Concert tickets' FROM sample_days WHERE n = 71
UNION ALL SELECT day + time '17:30', 'PAY_APEX', 'mia', 'jack', 185.00, 'New power points' FROM sample_days WHERE n = 103;

-- Saving
INSERT INTO sample_events (happens_at, kind, source, target, amount, reference)
SELECT day + time '07:00', 'TRANSFER', 'mia', 'mia_savings', 900.00, 'Kyoto trip' FROM sample_days WHERE dow = 5 AND n % 14 < 7
UNION ALL SELECT day + time '07:00', 'TRANSFER', 'priya', 'priya_savings', 2300.00, 'House deposit' FROM sample_days WHERE dom = 17
UNION ALL SELECT day + time '10:30', 'TRANSFER', 'mia_savings', 'mia', 600.00, 'Flights' FROM sample_days WHERE n = 96;

-- Everyday spending: on which days of the week, how likely, between which amounts and from what hour.
INSERT INTO sample_events (happens_at, kind, source, amount, party, mcc, category)
SELECT day + make_interval(hours => shop.hour, mins => (random() * 55)::int), shop.kind, shop.source,
       round((shop.low + random() * (shop.high - shop.low))::numeric, 2), shop.party, shop.mcc, shop.category
FROM (SELECT *, random() AS roll FROM sample_days CROSS JOIN (VALUES
    ('SHOP', 'mia',      'Lygon Street Grocer',    '5411', 'GROCERIES',      ARRAY[2, 6],             1.0,  38,  112, 17),
    ('SHOP', 'mia',      'Corner Cup Coffee',      '5814', 'DINING',         ARRAY[1, 2, 3, 4, 5],    0.7, 4.8,  6.2,  8),
    ('SHOP', 'mia',      'Metro Tram Top Up',      '4111', 'TRANSPORT',      ARRAY[1],                0.8,  25,   25,  8),
    ('SHOP', 'mia',      'Rathdowne Pharmacy',     '5912', 'HEALTH',         ARRAY[3],                0.3,  12,   46, 13),
    ('CARD', 'mia_card', 'Saffron Table',          '5812', 'DINING',         ARRAY[5, 6],             0.6,  34,   96, 19),
    ('CARD', 'mia_card', 'Moonrise Cinema',        '7832', 'ENTERTAINMENT',  ARRAY[7],                0.3,  21,   44, 18),
    ('CARD', 'mia_card', 'Paper Lantern Books',    '5942', 'SHOPPING',       ARRAY[3, 6],             0.3,  18,   72, 12),
    ('CARD', 'mia_card', 'Fern and Thread',        '5651', 'SHOPPING',       ARRAY[6],                0.4,  45,  160, 14),
    ('SHOP', 'priya',    'Sydney Road Market',     '5411', 'GROCERIES',      ARRAY[3, 7],             1.0,  44,  128, 16),
    ('SHOP', 'priya',    'Eastwind Fuel',          '5541', 'TRANSPORT',      ARRAY[1],                0.8,  58,   86,  7),
    ('SHOP', 'priya',    'Little Marrakesh',       '5812', 'DINING',         ARRAY[5],                0.7,  28,   84, 19),
    ('SHOP', 'priya',    'Cedar Yoga Studio',      '7997', 'ENTERTAINMENT',  ARRAY[2],                0.9,  24,   24, 18),
    ('SHOP', 'jack',     'King Street Hardware',   '5251', 'SHOPPING',       ARRAY[1, 3],             0.6,  32,  210,  7),
    ('SHOP', 'jack',     'Enmore Fruit and Veg',   '5411', 'GROCERIES',      ARRAY[2, 5],             0.9,  26,   82, 17),
    ('SHOP', 'jack',     'Eastwind Fuel',          '5541', 'TRANSPORT',      ARRAY[1, 4],             0.8,  62,   98,  6),
    ('SHOP', 'jack',     'The Anchor Hotel',       '5813', 'DINING',         ARRAY[5],                0.7,  22,   68, 19)
) AS places(kind, source, party, mcc, category, days, chance, low, high, hour)
WHERE dow = ANY (days) AND n > 0 OFFSET 0) AS shop  -- OFFSET 0: roll once per day and shop, not once per shop
WHERE roll < chance;

INSERT INTO sample_events (happens_at, kind, source, amount, party, mcc)
SELECT day + time '03:00', 'CARD', 'mia_card', 16.99, 'Streamly', '4899' FROM sample_days WHERE dom = 7
UNION ALL SELECT day + time '20:45', 'CARD', 'mia_card', 642.00, 'Southern Sky Airlines', '4511' FROM sample_days WHERE n = 96;

-- The nightly close on the last weekday of each month, and Mia clearing her card two days before it is due.
CREATE TEMP TABLE sample_month_ends ON COMMIT DROP AS
SELECT max(day) AS day FROM sample_days WHERE dow <= 5 AND day < date_trunc('month', now()) GROUP BY date_trunc('month', day);
INSERT INTO sample_events (happens_at, kind, target) SELECT day + time '23:05', 'CARD_STATEMENT', 'mia_card' FROM sample_month_ends;
INSERT INTO sample_events (happens_at, kind, target)
SELECT day + time '23:10', 'INTEREST', code FROM sample_month_ends, (VALUES ('mia_savings'), ('priya_savings')) AS s(code);
INSERT INTO sample_events (happens_at, kind, source, target, reference)
SELECT day + 23 + time '18:20', 'CARD_REPAY', 'mia', 'mia_card', 'Card repayment' FROM sample_month_ends;

DELETE FROM sample_events WHERE happens_at > now() OR happens_at < (SELECT first_day + time '09:30' FROM sample_settings);

INSERT INTO cards.cards (token, customer_id, account_id, last_four, created_at, status)
SELECT gen_random_uuid(), user_id, id, CASE code WHEN 'mia' THEN '4821' WHEN 'mia_card' THEN '7716' ELSE '3094' END,
       (SELECT first_day FROM sample_settings) + time '10:05', 'ACTIVE'
FROM sample_accounts WHERE code IN ('mia', 'mia_card', 'priya');

-- ---------------------------------------------------------------------------------------------------------------
-- Replay the events
-- ---------------------------------------------------------------------------------------------------------------
-- The business date of a moment: the next weekday when it falls on a weekend or after the 11 pm cutoff.
CREATE FUNCTION pg_temp.business_date(moment TIMESTAMPTZ) RETURNS DATE LANGUAGE sql AS $$
    SELECT min(day)::date FROM generate_series((moment + interval '1 hour')::date, (moment + interval '1 hour')::date + 3, interval '1 day') AS day
    WHERE EXTRACT(ISODOW FROM day) <= 5
$$;

-- One side of a movement: the new balance and its posting.
CREATE FUNCTION pg_temp.post(account BIGINT, operation UUID, delta NUMERIC, origin TEXT, moment TIMESTAMPTZ, words TEXT) RETURNS VOID
LANGUAGE sql AS $$
    WITH moved AS (UPDATE accounts_service.accounts SET balance = balance + delta, updated_at = moment WHERE id = account RETURNING *)
    INSERT INTO accounts_service.account_postings
        (account_id, operation_id, currency, amount, balance_after, source, user_id, posted_at, description)
    SELECT id, operation, currency, delta, balance, origin, user_id, moment, words FROM moved
$$;

-- A whole movement. A missing side is the general ledger account `other`.
CREATE FUNCTION pg_temp.move(operation UUID, origin TEXT, moment TIMESTAMPTZ, payer BIGINT, payee BIGINT, amount NUMERIC,
                             payer_words TEXT, payee_words TEXT, other TEXT DEFAULT 'CLEARING_NOSTRO') RETURNS VOID
LANGUAGE plpgsql AS $$
DECLARE
    entry BIGINT;
BEGIN
    IF payer IS NOT NULL THEN PERFORM pg_temp.post(payer, operation, -amount, origin, moment, payer_words); END IF;
    IF payee IS NOT NULL THEN PERFORM pg_temp.post(payee, operation, amount, origin, moment, payee_words); END IF;
    INSERT INTO accounts_service.journal_entries (operation_id, source, description, business_date, posted_at)
    VALUES (operation, origin, CASE WHEN origin = 'INTEREST' THEN payee_words END, pg_temp.business_date(moment), moment)
    RETURNING id INTO entry;
    INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, customer_account_id, side, currency, amount)
    SELECT entry, side.line_no,
           CASE WHEN side.account IS NULL THEN other
                WHEN a.credit_limit IS NOT NULL THEN 'CARD_RECEIVABLES' ELSE 'CUSTOMER_DEPOSITS' END,
           side.account, side.code, 'AUD', move.amount
    FROM (VALUES (1, payer, 'D'), (2, payee, 'C')) AS side(line_no, account, code)
    LEFT JOIN accounts_service.accounts a ON a.id = side.account;
END $$;

DO $$
DECLARE
    e RECORD;
    source sample_accounts;
    target sample_accounts;
    operation UUID;
    sent BIGINT;
    owed NUMERIC;
    at_utc TIMESTAMP;
BEGIN
    FOR e IN SELECT * FROM sample_events ORDER BY happens_at, id LOOP
        SELECT * INTO source FROM sample_accounts WHERE code = e.source;
        SELECT * INTO target FROM sample_accounts WHERE code = e.target;
        operation := gen_random_uuid();
        at_utc := e.happens_at AT TIME ZONE 'UTC';

        CASE e.kind
        WHEN 'OPENING' THEN
            PERFORM pg_temp.move(operation, 'OPENING', e.happens_at, NULL, target.id, e.amount, NULL, NULL);
        WHEN 'PAY_IN' THEN
            PERFORM pg_temp.move(operation, 'MOVEMENT', e.happens_at, NULL, target.id, e.amount, NULL, e.reference);
            INSERT INTO transactions_service.transactions (user_id, to_account_id, amount, type, description, status,
                created_at, processed_at, source_currency, category, counterparty_name)
            VALUES (target.user_id, target.id, e.amount, 'DEPOSIT', e.reference, 'COMPLETED', at_utc, at_utc, 'AUD', e.category, e.party);
        WHEN 'SHOP' THEN
            PERFORM pg_temp.move(operation, 'MOVEMENT', e.happens_at, source.id, NULL, e.amount, e.party, NULL);
            INSERT INTO transactions_service.transactions (user_id, from_account_id, amount, type, description, status,
                created_at, processed_at, source_currency, category, merchant_category_code, counterparty_name)
            VALUES (source.user_id, source.id, e.amount, 'WITHDRAWAL', e.party, 'COMPLETED', at_utc, at_utc, 'AUD', e.category, e.mcc, e.party);
        WHEN 'PAY' THEN
            PERFORM pg_temp.move(operation, 'MOVEMENT', e.happens_at, source.id, NULL, e.amount,
                CASE e.rail WHEN 'BPAY' THEN 'BPAY ' || e.party || ' ' || e.destination ELSE concat_ws(' ', 'Payment to', e.party, e.reference) END, NULL);
            INSERT INTO transactions_service.transactions (user_id, from_account_id, amount, type, description, status, created_at,
                processed_at, source_currency, category, merchant_category_code, counterparty_name, payment_rail, payee_destination)
            VALUES (source.user_id, source.id, e.amount, 'WITHDRAWAL', e.reference, 'COMPLETED', at_utc, at_utc, 'AUD', e.category,
                e.mcc, e.party, e.rail, e.destination);
        WHEN 'PAY_APEX' THEN
            PERFORM pg_temp.move(operation, 'MOVEMENT', e.happens_at, source.id, target.id, e.amount,
                concat_ws(' ', 'Payment to', target.owner, e.reference), concat_ws(' ', 'Payment from', source.owner, e.reference));
            INSERT INTO transactions_service.transactions (user_id, from_account_id, amount, type, description, status, created_at,
                processed_at, source_currency, category, counterparty_name, payment_rail, payee_destination,
                payee_account_id, payee_user_id, payer_name)
            SELECT source.user_id, source.id, e.amount, 'WITHDRAWAL', e.reference, 'COMPLETED', at_utc, at_utc, 'AUD', 'TRANSFER',
                target.owner, 'ACCOUNT', overlay(bsb PLACING '-' FROM 4 FOR 0) || ' ' || target.number, target.id, target.user_id, source.owner
            FROM sample_settings RETURNING id INTO sent;
            INSERT INTO transactions_service.transactions (user_id, to_account_id, amount, type, description, status, created_at,
                processed_at, source_currency, category, counterparty_name, received_from_id)
            VALUES (target.user_id, target.id, e.amount, 'DEPOSIT', e.reference, 'COMPLETED', at_utc, at_utc, 'AUD', 'TRANSFER', source.owner, sent);
        WHEN 'CARD' THEN
            PERFORM pg_temp.move(operation, 'MOVEMENT', e.happens_at, source.id, NULL, e.amount, e.party, NULL);
            INSERT INTO cards.authorizations (id, card_token, idempotency_key, amount, merchant, merchant_category, approved, reason, state, lease_until)
            SELECT operation, token, operation::text, e.amount::text, e.party, e.mcc, TRUE, 'OK', 'FINAL', e.happens_at
            FROM cards.cards WHERE account_id = source.id;
        WHEN 'TRANSFER', 'CARD_REPAY' THEN
            owed := e.amount;
            IF e.kind = 'CARD_REPAY' THEN
                SELECT closing_balance INTO owed FROM accounts_service.credit_card_statements
                WHERE account_id = target.id AND statement_date < e.happens_at::date ORDER BY statement_date DESC LIMIT 1;
                UPDATE accounts_service.credit_card_statements SET outcome = 'PAID'
                WHERE account_id = target.id AND outcome IS NULL AND due_date < CURRENT_DATE AND statement_date < e.happens_at::date;
            END IF;
            PERFORM pg_temp.move(operation, 'MOVEMENT', e.happens_at, source.id, target.id, owed, e.reference, e.reference);
            INSERT INTO transactions_service.transactions (user_id, from_account_id, to_account_id, amount, type, description, status,
                created_at, processed_at, source_currency, category)
            VALUES (source.user_id, source.id, target.id, owed, 'TRANSFER', e.reference, 'COMPLETED', at_utc, at_utc, 'AUD', 'TRANSFER');
        WHEN 'CARD_STATEMENT' THEN
            SELECT greatest(-balance, 0) INTO owed FROM accounts_service.accounts WHERE id = target.id;
            INSERT INTO accounts_service.credit_card_statements (account_id, statement_date, closing_balance, minimum_due, due_date, outcome)
            VALUES (target.id, e.happens_at::date, owed, least(owed, greatest(25, round(owed * 0.02 + 0.0049, 2))), e.happens_at::date + 25,
                CASE WHEN owed = 0 THEN 'NOTHING_DUE' END);
        WHEN 'INTEREST' THEN
            -- 2.50% a year on each day's closing balance this month, whole cents.
            SELECT trunc(sum((SELECT balance_after FROM accounts_service.account_postings p
                              WHERE p.account_id = target.id AND p.posted_at < day + interval '1 day' ORDER BY id DESC LIMIT 1)) * 0.025 / 365, 2)
            INTO owed FROM generate_series(date_trunc('month', e.happens_at), e.happens_at, interval '1 day') AS day;
            PERFORM pg_temp.move(operation, 'INTEREST', e.happens_at, NULL, target.id, owed, NULL, 'Interest to ' || e.happens_at::date, 'INTEREST_EXPENSE');
        END CASE;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------------------------
-- Saved payees, what is scheduled next, and data sharing
-- ---------------------------------------------------------------------------------------------------------------
INSERT INTO transactions_service.payees (id, user_id, rail, name, destination, bsb, account_number, pay_id, biller_code, crn, created_at)
SELECT gen_random_uuid(), a.user_id, p.rail, p.name, p.destination, p.bsb, p.number, p.pay_id, p.biller, p.crn, s.first_day + time '11:00'
FROM sample_settings s, (VALUES
    ('mia',   'ACCOUNT', 'Carlton Property Group', '999-123 104455667', '999123', '104455667', NULL, NULL, NULL),
    ('mia',   'BPAY',    'Southern Light Energy',  'Biller 104521 Ref 1234566', NULL, NULL, NULL, '104521', '1234566'),
    ('mia',   'BPAY',    'Wattle Telecom',         'Biller 127746 Ref 8800120', NULL, NULL, NULL, '127746', '8800120'),
    ('mia',   'PAYID',   'Sam Taylor',             '+61400111222', NULL, NULL, '+61400111222', NULL, NULL),
    ('priya', 'ACCOUNT', 'Merri Creek Rentals',    '999-123 220011889', '999123', '220011889', NULL, NULL, NULL),
    ('priya', 'BPAY',    'Coastline Health Fund',  'Biller 152667 Ref 4417721', NULL, NULL, NULL, '152667', '4417721'),
    ('jack',  'ACCOUNT', 'King Street Lettings',   '999-123 330077142', '999123', '330077142', NULL, NULL, NULL),
    ('jack',  'BPAY',    'Motorway Tolls Direct',  'Biller 160934 Ref 5550017', NULL, NULL, NULL, '160934', '5550017')
) AS p(code, rail, name, destination, bsb, number, pay_id, biller, crn) JOIN sample_accounts a ON a.code = p.code
UNION ALL
SELECT gen_random_uuid(), owner.user_id, 'ACCOUNT', friend.owner, overlay(s.bsb PLACING '-' FROM 4 FOR 0) || ' ' || friend.number,
       s.bsb, friend.number, NULL, NULL, NULL, s.first_day + time '11:05'
FROM sample_settings s, (VALUES ('priya', 'mia'), ('jack', 'mia'), ('mia', 'jack')) AS pair(code, friend_code)
JOIN sample_accounts owner ON owner.code = pair.code JOIN sample_accounts friend ON friend.code = pair.friend_code;

INSERT INTO transactions_service.scheduled_payments (id, user_id, idempotency_key, from_account_id, payee_id, rail, payee_name,
    payee_destination, amount, reference, frequency, start_date, next_date, status, created_at)
SELECT gen_random_uuid(), a.user_id, gen_random_uuid()::text, a.id, p.id, p.rail, p.name, p.destination, plan.amount, plan.reference,
       'MONTHLY', plan.next_date, plan.next_date, 'ACTIVE', now()
FROM (VALUES
    ('mia',   'Carlton Property Group', 1950.00, 'Rent 4/12 Example St', (date_trunc('month', now()) + interval '1 month 1 day')::date),
    ('priya', 'Merri Creek Rentals',    2100.00, 'Rent',                 (date_trunc('month', now()) + interval '1 month 1 day')::date),
    ('priya', 'Mia Nguyen',               62.50, 'Power and internet',   (date_trunc('month', now()) + interval '1 month 12 days')::date)
) AS plan(code, payee, amount, reference, next_date)
JOIN sample_accounts a ON a.code = plan.code
JOIN transactions_service.payees p ON p.user_id = a.user_id AND p.name = plan.payee;

-- Two apps customers can share data with. Their secrets are random and thrown away, so nobody can sign in as them:
-- register a recipient as described in docs/open-banking.md to call the recipient API.
INSERT INTO openbanking.recipients (id, client_id, name, secret_hash, active, created_at)
SELECT gen_random_uuid(), app.client_id, app.name, encode(sha256((gen_random_uuid()::text || gen_random_uuid()::text)::bytea), 'hex'), TRUE, s.first_day
FROM sample_settings s, (VALUES ('pocketwise', 'Pocketwise Budgeting'), ('brightlend', 'Brightlend Home Loans')) AS app(client_id, name)
ON CONFLICT (client_id) DO NOTHING;

WITH shared AS (
    INSERT INTO openbanking.consents (id, customer_id, recipient_id, scopes, account_ids, status, created_at, expires_at, revoked_at)
    SELECT gen_random_uuid(), a.user_id, r.id, plan.scopes::jsonb, jsonb_build_array(a.id), plan.status,
           now() - plan.age, now() - plan.age + interval '180 days', CASE WHEN plan.status = 'REVOKED' THEN now() - plan.age + interval '9 days' END
    FROM (VALUES
        ('mia', 'pocketwise', '["bank:accounts.basic:read", "bank:accounts.balances:read", "bank:transactions:read"]', 'ACTIVE',  interval '40 days'),
        ('mia', 'brightlend', '["bank:accounts.basic:read", "bank:accounts.balances:read"]',                          'REVOKED', interval '75 days')
    ) AS plan(code, client_id, scopes, status, age)
    JOIN sample_accounts a ON a.code = plan.code JOIN openbanking.recipients r ON r.client_id = plan.client_id
    RETURNING *)
INSERT INTO openbanking.data_access_log (consent_id, recipient_id, customer_id, endpoint, account_id, outcome, status_code, accessed_at)
SELECT shared.id, recipient_id, customer_id, '/cds-au/v1/banking/accounts/' || (account_ids->>0) || visit.path, (account_ids->>0)::bigint,
       'GRANTED', 200, created_at + visit.age
FROM shared, (VALUES ('/balance', interval '3 minutes'), ('/balance', interval '7 days')) AS visit(path, age);

-- ---------------------------------------------------------------------------------------------------------------
-- Everything has to agree before it is kept
-- ---------------------------------------------------------------------------------------------------------------
DO $$
DECLARE
    broken TEXT;
BEGIN
    SELECT string_agg(s.code, ', ') INTO broken
    FROM sample_accounts s JOIN accounts_service.accounts a ON a.id = s.id
    WHERE a.balance <> (SELECT sum(amount) FROM accounts_service.account_postings WHERE account_id = a.id)
       OR a.balance <> (SELECT sum(CASE side WHEN 'C' THEN amount ELSE -amount END) FROM accounts_service.journal_lines WHERE customer_account_id = a.id)
       OR a.balance < -COALESCE(a.credit_limit, 0)
       OR EXISTS (SELECT 1 FROM accounts_service.account_postings WHERE account_id = a.id AND balance_after < -COALESCE(a.credit_limit, 0));
    IF broken IS NOT NULL THEN
        RAISE EXCEPTION 'The sample history does not add up for: %', broken;
    END IF;
END $$;

SELECT u.username, a.account_number, COALESCE(a.nickname, a.account_type) AS account, a.balance,
       (SELECT count(*) FROM accounts_service.account_postings p WHERE p.account_id = a.id) AS postings
FROM sample_accounts s JOIN accounts_service.accounts a ON a.id = s.id JOIN user_service.users u ON u.id = a.user_id ORDER BY a.id;
COMMIT;
