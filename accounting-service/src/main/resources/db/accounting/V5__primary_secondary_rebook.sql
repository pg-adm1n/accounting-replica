-- Primary bookings: system-defined lines per (PKO, business type, event status, book kind). Not bank-customizable.
-- Client cash lines go to the net position first; the engine then moves their total to the client account.
CREATE TABLE primary_rule (
    rule_id             INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pko_code            TEXT NOT NULL,
    biz_type            TEXT NOT NULL,
    event_status        TEXT NOT NULL,
    book_kind           TEXT NOT NULL,
    target_role         TEXT NOT NULL,          -- CLIENT_ACC | CLIENT_DEPOT | SETTLEMENT_SUSPENSE
    side                TEXT NOT NULL CHECK (side IN ('DR', 'CR')),
    affects_contractual BOOLEAN NOT NULL,
    affects_actual      BOOLEAN NOT NULL,
    -- System-defined counter role. Set for the trade-date in-transit leg, so the suspense the trade date credits
    -- is the one settlement clears; NULL means the bank's booking_rule chooses the destination.
    counter_role        TEXT,
    CONSTRAINT primary_rule_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code)
);

INSERT INTO primary_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual, counter_role) VALUES
    ('IFRS_PKO',       'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'CR', TRUE,  TRUE, NULL),
    ('LOCAL_GAAP_PKO', 'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'CR', TRUE,  TRUE, NULL),
    -- WIRE_OUT, IFRS: trade date on the contractual basis, settlement clears suspense and settles the client (actual)
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  FALSE, 'SETTLEMENT_SUSPENSE'),
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'FEE',       'CLIENT_ACC',          'DR', TRUE,  FALSE, NULL),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'SETTLEMENT_SUSPENSE', 'DR', TRUE,  FALSE, NULL),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', FALSE, TRUE, NULL),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', FALSE, TRUE, NULL),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  TRUE, NULL),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', TRUE,  TRUE, NULL),
    -- SEC_BUY: the client pays cash and receives the securities into the depot
    ('IFRS_PKO',       'SEC_BUY',  'TEMP_BOOKED', 'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  FALSE, 'SETTLEMENT_SUSPENSE'),
    ('IFRS_PKO',       'SEC_BUY',  'TEMP_BOOKED', 'FEE',       'CLIENT_ACC',          'DR', TRUE,  FALSE, NULL),
    ('IFRS_PKO',       'SEC_BUY',  'TEMP_BOOKED', 'QUANTITY',  'CLIENT_DEPOT',        'CR', TRUE,  FALSE, NULL),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'PRINCIPAL', 'SETTLEMENT_SUSPENSE', 'DR', TRUE,  FALSE, NULL),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', FALSE, TRUE, NULL),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', FALSE, TRUE, NULL),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'QUANTITY',  'CLIENT_DEPOT',        'CR', FALSE, TRUE, NULL),
    ('LOCAL_GAAP_PKO', 'SEC_BUY',  'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  TRUE, NULL),
    ('LOCAL_GAAP_PKO', 'SEC_BUY',  'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', TRUE,  TRUE, NULL),
    ('LOCAL_GAAP_PKO', 'SEC_BUY',  'BOOKED',      'QUANTITY',  'CLIENT_DEPOT',        'CR', TRUE,  TRUE, NULL);

-- Secondary (counter) bookings: the bank chooses the destination per book kind (unless the primary rule fixes it). Each primary line gets a
-- counter line of the opposite sign, on the same bases, at the destination's position.
DROP TABLE booking_rule;
CREATE TABLE booking_rule (
    rule_id      INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pko_code     TEXT NOT NULL,
    biz_type     TEXT NOT NULL,
    event_status TEXT NOT NULL,
    book_kind    TEXT NOT NULL,
    dest_role    TEXT NOT NULL,                 -- a system_account role
    CONSTRAINT booking_rule_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code),
    UNIQUE (pko_code, biz_type, event_status, book_kind)
);

INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, dest_role) VALUES
    ('IFRS_PKO',       'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'BANK_CASH'),
    ('LOCAL_GAAP_PKO', 'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'BANK_CASH'),
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'FEE',       'FEE_INCOME'),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'BANK_CASH'),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'FEE',       'FEE_INCOME'),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'BANK_CASH'),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'FEE',       'FEE_INCOME'),
    ('IFRS_PKO',       'SEC_BUY',  'TEMP_BOOKED', 'FEE',       'SEC_FEE_INCOME'),
    ('IFRS_PKO',       'SEC_BUY',  'TEMP_BOOKED', 'QUANTITY',  'CUSTODIAN_DEPOT'),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'PRINCIPAL', 'BANK_CASH'),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'FEE',       'SEC_FEE_INCOME'),
    ('IFRS_PKO',       'SEC_BUY',  'BOOKED',      'QUANTITY',  'CUSTODIAN_DEPOT'),
    ('LOCAL_GAAP_PKO', 'SEC_BUY',  'BOOKED',      'PRINCIPAL', 'BANK_CASH'),
    ('LOCAL_GAAP_PKO', 'SEC_BUY',  'BOOKED',      'FEE',       'SEC_FEE_INCOME'),
    ('LOCAL_GAAP_PKO', 'SEC_BUY',  'BOOKED',      'QUANTITY',  'CUSTODIAN_DEPOT');

-- Net position (always nets to zero per booking) and a separate income account for securities commission.
INSERT INTO system_account (role, account_id) VALUES
    ('NET_POSITION',   'ACC_NET'),
    ('SEC_FEE_INCOME', 'ACC_FEE_SEC');
INSERT INTO position (pos_id, account_id, pko_code, pos_type) VALUES
    ('POS_IFRS_NET',     'ACC_NET',     'IFRS_PKO',       'NET'),
    ('POS_LGAAP_NET',    'ACC_NET',     'LOCAL_GAAP_PKO', 'NET'),
    ('POS_IFRS_FEE_SEC', 'ACC_FEE_SEC', 'IFRS_PKO',       'FEE_INCOME'),
    ('POS_LGAAP_FEE_SEC','ACC_FEE_SEC', 'LOCAL_GAAP_PKO', 'FEE_INCOME');

-- Rebook: an order's bookings come in generations. A rebook mirrors the current generation (event status
-- REBOOKED) and posts every event again, with today's rules, as the next generation.
ALTER TABLE booking_tx DROP CONSTRAINT booking_tx_ref_id_pko_code_event_status_fkey;
ALTER TABLE booking_batch ADD COLUMN generation INT NOT NULL DEFAULT 0;
ALTER TABLE booking_batch DROP CONSTRAINT booking_batch_pkey;
ALTER TABLE booking_batch ADD PRIMARY KEY (ref_id, pko_code, event_status, generation);
ALTER TABLE booking_tx ADD COLUMN generation INT NOT NULL DEFAULT 0;
ALTER TABLE booking_tx ADD CONSTRAINT booking_tx_batch_fk FOREIGN KEY (ref_id, pko_code, event_status, generation)
    REFERENCES booking_batch (ref_id, pko_code, event_status, generation);

-- What each event asked for, so a rebook can post it again.
CREATE TABLE booking_event (
    event_id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ref_id            TEXT NOT NULL,
    event_status      TEXT NOT NULL,
    generation        INT NOT NULL,
    biz_type          TEXT NOT NULL,
    client_account_id TEXT NOT NULL,
    depot_id          TEXT,
    asset_id          TEXT,
    UNIQUE (ref_id, event_status, generation)
);

CREATE TABLE booking_event_amount (
    event_id  BIGINT NOT NULL REFERENCES booking_event (event_id),
    book_kind TEXT NOT NULL,
    amount    NUMERIC(19, 2) NOT NULL,
    PRIMARY KEY (event_id, book_kind)
);
