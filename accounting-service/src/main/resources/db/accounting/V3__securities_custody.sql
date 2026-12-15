-- A position now holds one asset: a currency (CASH) or a security id such as an ISIN (SECURITY, in quantities).
ALTER TABLE position RENAME COLUMN currency TO asset;
ALTER TABLE position ALTER COLUMN asset DROP DEFAULT;
ALTER TABLE position ALTER COLUMN asset TYPE TEXT;
ALTER TABLE position ALTER COLUMN asset SET DEFAULT 'USD';
ALTER TABLE position ADD COLUMN asset_kind TEXT NOT NULL DEFAULT 'CASH' CHECK (asset_kind IN ('CASH', 'SECURITY'));
ALTER TABLE position DROP CONSTRAINT position_account_id_pko_code_key;
ALTER TABLE position ADD CONSTRAINT position_account_asset_pko_key UNIQUE (account_id, asset, pko_code);
ALTER TABLE position ADD CONSTRAINT position_cash_is_usd CHECK ((asset_kind = 'CASH') = (asset = 'USD'));

-- Amount components a business type cannot be booked without (FEE stays optional).
CREATE TABLE required_book_kind (
    biz_type  TEXT NOT NULL,
    book_kind TEXT NOT NULL,
    PRIMARY KEY (biz_type, book_kind)
);
INSERT INTO required_book_kind (biz_type, book_kind) VALUES
    ('DEPOSIT',  'PRINCIPAL'),
    ('WIRE_OUT', 'PRINCIPAL'),
    ('SEC_BUY',  'PRINCIPAL'),
    ('SEC_BUY',  'QUANTITY');

-- Client C buys securities. Securities positions open on first booking; only cash accounts are seeded.
INSERT INTO position (pos_id, account_id, pko_code, pos_type) VALUES
    ('POS_IFRS_CLI_C',  'ACC_CLIENT_C', 'IFRS_PKO',       'CLIENT_CASH'),
    ('POS_LGAAP_CLI_C', 'ACC_CLIENT_C', 'LOCAL_GAAP_PKO', 'CLIENT_CASH');

-- The bank's own securities account at the custodian / CSD.
INSERT INTO system_account (role, account_id) VALUES ('CUSTODIAN_DEPOT', 'DEP_CUSTODIAN');

INSERT INTO pko_routing (biz_type, event_status, pko_code) VALUES
    ('SEC_BUY', 'TEMP_BOOKED', 'IFRS_PKO'),         -- trade date: IFRS only
    ('SEC_BUY', 'BOOKED',      'IFRS_PKO'),         -- settlement date: both
    ('SEC_BUY', 'BOOKED',      'LOCAL_GAAP_PKO');

INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual) VALUES
    -- SEC_BUY, IFRS, trade date (contractual only): cash owed to the market sits in suspense;
    -- the client is entitled to the securities, which the bank will receive at the custodian.
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'PRINCIPAL', 'SETTLEMENT_SUSPENSE', 'CR', TRUE,  FALSE),
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'FEE',       'CLIENT_ACC',          'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'FEE',       'FEE_INCOME',          'CR', TRUE,  FALSE),
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'QUANTITY',  'CUSTODIAN_DEPOT',     'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'SEC_BUY', 'TEMP_BOOKED', 'QUANTITY',  'CLIENT_DEPOT',        'CR', TRUE,  FALSE),
    -- SEC_BUY, IFRS, settlement: cash leaves the nostro against suspense (contractual) and the client (actual);
    -- the securities arrive (actual).
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'PRINCIPAL', 'SETTLEMENT_SUSPENSE', 'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'PRINCIPAL', 'BANK_CASH',           'CR', TRUE,  TRUE),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', FALSE, TRUE),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', FALSE, TRUE),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'FEE',       'FEE_INCOME',          'CR', FALSE, TRUE),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'QUANTITY',  'CUSTODIAN_DEPOT',     'DR', FALSE, TRUE),
    ('IFRS_PKO',       'SEC_BUY', 'BOOKED',      'QUANTITY',  'CLIENT_DEPOT',        'CR', FALSE, TRUE),
    -- SEC_BUY, Local GAAP, settlement: everything in one step, both bases.
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'PRINCIPAL', 'BANK_CASH',           'CR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'FEE',       'FEE_INCOME',          'CR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'QUANTITY',  'CUSTODIAN_DEPOT',     'DR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'SEC_BUY', 'BOOKED',      'QUANTITY',  'CLIENT_DEPOT',        'CR', TRUE,  TRUE);
