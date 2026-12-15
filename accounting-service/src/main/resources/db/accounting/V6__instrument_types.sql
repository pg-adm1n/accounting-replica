-- Instrument types: a security master, 4-decimal quantities, and business types for bonds, sells,
-- exchange-traded futures and options. Upstream computes every amount (price x quantity, accrued interest,
-- variation margin, premium); accounting books what it is given.

-- Security master. Derivatives carry their contract terms; cash instruments have none.
CREATE TABLE security (
    asset_id            TEXT PRIMARY KEY CHECK (asset_id ~ '^[A-Z0-9][A-Z0-9_.-]*$' AND asset_id <> 'USD'),
    name                TEXT NOT NULL,
    instrument_type     TEXT NOT NULL CHECK (instrument_type IN ('EQUITY', 'BOND', 'FUND', 'FUTURE', 'OPTION')),
    contract_multiplier NUMERIC(19, 4) CHECK (contract_multiplier > 0),
    expiry_date         DATE,
    CONSTRAINT security_derivative_terms CHECK (
        (instrument_type IN ('FUTURE', 'OPTION')) = (contract_multiplier IS NOT NULL AND expiry_date IS NOT NULL))
);

-- Securities booked before the master existed are taken to be equities, so their orders can still settle.
-- They go in first: a sample below never reclassifies a security already in use.
INSERT INTO security (asset_id, name, instrument_type)
SELECT DISTINCT asset, asset, 'EQUITY' FROM position WHERE asset_kind = 'SECURITY';

INSERT INTO security (asset_id, name, instrument_type, contract_multiplier, expiry_date) VALUES
    ('US0378331005',      'Sample equity',                   'EQUITY', NULL, NULL),
    ('XS0000000002',      'Sample bond (nominal)',           'BOND',   NULL, NULL),
    ('LU0000000003',      'Sample fund (units)',             'FUND',   NULL, NULL),
    ('FUT_IDX_2703',      'Sample index future Mar 2027',    'FUTURE', 50,   '2027-03-19'),
    ('OPT_IDX_2703_C100', 'Sample index call Mar 2027 @100', 'OPTION', 100,  '2027-03-19')
ON CONFLICT DO NOTHING;

-- Which instrument types each business type trades. A business type listed here needs an assetId from the master.
CREATE TABLE biz_type_instrument (
    biz_type        TEXT NOT NULL,
    instrument_type TEXT NOT NULL CHECK (instrument_type IN ('EQUITY', 'BOND', 'FUND', 'FUTURE', 'OPTION')),
    PRIMARY KEY (biz_type, instrument_type)
);

INSERT INTO biz_type_instrument (biz_type, instrument_type)
SELECT b, i FROM (VALUES ('SEC_BUY'), ('SEC_SELL')) AS bt(b) CROSS JOIN (VALUES ('EQUITY'), ('BOND'), ('FUND')) AS it(i)
UNION ALL
SELECT b, 'FUTURE' FROM (VALUES ('FUT_BUY'), ('FUT_SELL'), ('VAR_MARGIN_IN'), ('VAR_MARGIN_OUT')) AS bt(b)
UNION ALL
SELECT b, 'OPTION' FROM (VALUES ('OPT_BUY'), ('OPT_SELL'), ('OPT_EXERCISE'), ('OPT_EXPIRE')) AS bt(b);

-- Quantities up to 4 decimals (fund units); cash stays at 2, checked by the engine. 17 integer digits as before.
ALTER TABLE position
    ALTER COLUMN contractual_balance TYPE NUMERIC(21, 4),
    ALTER COLUMN actual_balance TYPE NUMERIC(21, 4);
ALTER TABLE booking_tx
    ALTER COLUMN contractual_delta TYPE NUMERIC(21, 4),
    ALTER COLUMN actual_delta TYPE NUMERIC(21, 4);
ALTER TABLE booking_event_amount ALTER COLUMN amount TYPE NUMERIC(21, 4);

-- Exchange-traded contracts are held against the clearing house, not the custodian. A client depot already
-- named DEP_CCP would stop settling once it is a system account, so refuse to migrate rather than strand it.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM position WHERE account_id = 'DEP_CCP') THEN
        RAISE EXCEPTION 'DEP_CCP is already used as a depot; rename it before migrating';
    END IF;
END $$;
INSERT INTO system_account (role, account_id) VALUES ('CLEARING_HOUSE', 'DEP_CCP');

-- Bonds: the buyer also pays the seller's accrued interest. It travels like the principal.
INSERT INTO primary_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual, counter_role) VALUES
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'ACCRUED_INTEREST', 'CLIENT_ACC',          'DR', TRUE,  FALSE, 'SETTLEMENT_SUSPENSE'),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'ACCRUED_INTEREST', 'SETTLEMENT_SUSPENSE', 'DR', TRUE,  FALSE, NULL),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'ACCRUED_INTEREST', 'CLIENT_ACC',          'DR', FALSE, TRUE,  NULL),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'ACCRUED_INTEREST', 'CLIENT_ACC',          'DR', TRUE,  TRUE,  NULL);
INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, dest_role) VALUES
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED', 'ACCRUED_INTEREST', 'BANK_CASH'),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED', 'ACCRUED_INTEREST', 'BANK_CASH');

-- SEC_SELL mirrors SEC_BUY: the client delivers the securities and receives the cash; the fee is still a debit.
INSERT INTO pko_routing (biz_type, event_status, pko_code) VALUES
    ('SEC_SELL', 'TEMP_BOOKED', 'IFRS_PKO'),
    ('SEC_SELL', 'BOOKED',      'IFRS_PKO'),
    ('SEC_SELL', 'BOOKED',      'LOCAL_GAAP_PKO');
INSERT INTO required_book_kind (biz_type, book_kind) VALUES ('SEC_SELL', 'PRINCIPAL'), ('SEC_SELL', 'QUANTITY');
INSERT INTO primary_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual, counter_role)
SELECT pko_code, 'SEC_SELL', event_status, book_kind, target_role,
       CASE WHEN book_kind = 'FEE' THEN side WHEN side = 'DR' THEN 'CR' ELSE 'DR' END,
       affects_contractual, affects_actual, counter_role
FROM primary_rule WHERE biz_type = 'SEC_BUY' ORDER BY rule_id;
INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, dest_role)
SELECT pko_code, 'SEC_SELL', event_status, book_kind, dest_role FROM booking_rule WHERE biz_type = 'SEC_BUY' ORDER BY rule_id;

-- Exchange-traded derivatives settle on the day: one BOOKED event, both PKOs, both bases. Contracts are
-- quantities (client depot against the clearing house); premium, variation margin and exercise cash are client cash.
CREATE TEMPORARY TABLE derivative_rule (biz_type TEXT, book_kind TEXT, target_role TEXT, side TEXT, dest_role TEXT, required BOOLEAN);
INSERT INTO derivative_rule VALUES
    ('FUT_BUY',        'QUANTITY',          'CLIENT_DEPOT', 'CR', 'CLEARING_HOUSE', TRUE),
    ('FUT_BUY',        'FEE',               'CLIENT_ACC',   'DR', 'SEC_FEE_INCOME', FALSE),
    ('FUT_SELL',       'QUANTITY',          'CLIENT_DEPOT', 'DR', 'CLEARING_HOUSE', TRUE),
    ('FUT_SELL',       'FEE',               'CLIENT_ACC',   'DR', 'SEC_FEE_INCOME', FALSE),
    -- daily mark-to-market: the client gains (IN) or loses (OUT) cash
    ('VAR_MARGIN_IN',  'VARIATION_MARGIN',  'CLIENT_ACC',   'CR', 'BANK_CASH',      TRUE),
    ('VAR_MARGIN_OUT', 'VARIATION_MARGIN',  'CLIENT_ACC',   'DR', 'BANK_CASH',      TRUE),
    -- options are meant to be held long only (writing needs margin, which is not modelled); holdings are not checked
    ('OPT_BUY',        'QUANTITY',          'CLIENT_DEPOT', 'CR', 'CLEARING_HOUSE', TRUE),
    ('OPT_BUY',        'PREMIUM',           'CLIENT_ACC',   'DR', 'BANK_CASH',      TRUE),
    ('OPT_BUY',        'FEE',               'CLIENT_ACC',   'DR', 'SEC_FEE_INCOME', FALSE),
    ('OPT_SELL',       'QUANTITY',          'CLIENT_DEPOT', 'DR', 'CLEARING_HOUSE', TRUE),
    ('OPT_SELL',       'PREMIUM',           'CLIENT_ACC',   'CR', 'BANK_CASH',      TRUE),
    ('OPT_SELL',       'FEE',               'CLIENT_ACC',   'DR', 'SEC_FEE_INCOME', FALSE),
    -- exercise closes the contracts; a cash-settled exercise pays the client PRINCIPAL. A physically settled
    -- exercise books no cash here: upstream books the underlying as its own SEC_BUY / SEC_SELL.
    ('OPT_EXERCISE',   'QUANTITY',          'CLIENT_DEPOT', 'DR', 'CLEARING_HOUSE', TRUE),
    ('OPT_EXERCISE',   'PRINCIPAL',         'CLIENT_ACC',   'CR', 'BANK_CASH',      FALSE),
    ('OPT_EXERCISE',   'FEE',               'CLIENT_ACC',   'DR', 'SEC_FEE_INCOME', FALSE),
    ('OPT_EXPIRE',     'QUANTITY',          'CLIENT_DEPOT', 'DR', 'CLEARING_HOUSE', TRUE);

INSERT INTO pko_routing (biz_type, event_status, pko_code)
SELECT DISTINCT r.biz_type, 'BOOKED', p.pko_code
FROM derivative_rule r CROSS JOIN (VALUES ('IFRS_PKO'), ('LOCAL_GAAP_PKO')) AS p(pko_code);
INSERT INTO required_book_kind (biz_type, book_kind) SELECT biz_type, book_kind FROM derivative_rule WHERE required;
INSERT INTO primary_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual)
SELECT p.pko_code, r.biz_type, 'BOOKED', r.book_kind, r.target_role, r.side, TRUE, TRUE
FROM derivative_rule r CROSS JOIN (VALUES ('IFRS_PKO'), ('LOCAL_GAAP_PKO')) AS p(pko_code)
ORDER BY p.pko_code, r.biz_type, r.book_kind;
INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, dest_role)
SELECT p.pko_code, r.biz_type, 'BOOKED', r.book_kind, r.dest_role
FROM derivative_rule r CROSS JOIN (VALUES ('IFRS_PKO'), ('LOCAL_GAAP_PKO')) AS p(pko_code)
ORDER BY p.pko_code, r.biz_type, r.book_kind;
DROP TABLE derivative_rule;
