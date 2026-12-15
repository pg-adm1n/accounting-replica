-- Consolidated DDL: the final schema of both databases after every Flyway migration
-- (accounting V1–V6, gl V1–V4). Reference only, schema without seed data.
-- The services still build their databases from the migrations under
-- */src/main/resources/db/; when a migration changes the schema, update this file too.
-- Run with psql against a server that has the two databases: psql -f db/schema.sql

-- =====================================================================================
-- accounting: journal, positions and booking rules (written only by accounting-service)
-- =====================================================================================
\connect accounting

-- PKO master data: every pko_code below names one of these.
CREATE TABLE pko (
    pko_code TEXT PRIMARY KEY,
    name     TEXT NOT NULL
);

-- One position per (account, asset, PKO). Balances are debit-positive.
-- asset is a currency (CASH, only USD, 2 decimals) or a security id (SECURITY, in quantities, up to 4 decimals).
CREATE TABLE position (
    pos_id              TEXT PRIMARY KEY,
    account_id          TEXT NOT NULL,
    pko_code            TEXT NOT NULL,
    pos_type            TEXT NOT NULL,          -- BANK_CASH | CLIENT_CASH | SETTLEMENT_SUSPENSE | FEE_INCOME | NET
                                                -- | CLIENT_SECURITIES | CUSTODY_SECURITIES | CLEARING_CONTRACTS
    asset               TEXT NOT NULL DEFAULT 'USD',
    contractual_balance NUMERIC(21, 4) NOT NULL DEFAULT 0,   -- trade-date basis
    actual_balance      NUMERIC(21, 4) NOT NULL DEFAULT 0,   -- settlement-date basis
    version             BIGINT NOT NULL DEFAULT 0,
    asset_kind          TEXT NOT NULL DEFAULT 'CASH' CHECK (asset_kind IN ('CASH', 'SECURITY')),
    UNIQUE (pos_id, pko_code),
    CONSTRAINT position_account_asset_pko_key UNIQUE (account_id, asset, pko_code),
    CONSTRAINT position_cash_is_usd CHECK ((asset_kind = 'CASH') = (asset = 'USD')),
    CONSTRAINT position_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code)
);

-- Account determination for non-client roles (incl. NET_POSITION, CUSTODIAN_DEPOT).
CREATE TABLE system_account (
    role       TEXT PRIMARY KEY,
    account_id TEXT NOT NULL
);

-- Which PKOs book a given (business type, event status).
CREATE TABLE pko_routing (
    biz_type     TEXT NOT NULL,
    event_status TEXT NOT NULL,
    pko_code     TEXT NOT NULL,
    PRIMARY KEY (biz_type, event_status, pko_code),
    CONSTRAINT pko_routing_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code)
);

-- Amount components a business type cannot be booked without.
CREATE TABLE required_book_kind (
    biz_type  TEXT NOT NULL,
    book_kind TEXT NOT NULL,
    PRIMARY KEY (biz_type, book_kind)
);

-- Primary bookings: system-defined lines per (PKO, business type, event status, book kind).
-- Client cash lines go to the net position first; the engine moves their total to the client account.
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
    counter_role        TEXT,                   -- system-fixed counter; NULL: booking_rule decides
    CONSTRAINT primary_rule_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code)
);

-- Secondary (counter) bookings: the bank's destination per book kind.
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

-- Idempotency claim: one batch per (order, PKO, event status, generation).
-- event_status includes REVERSED (Storno) and REBOOKED (mirror before a rebook).
CREATE TABLE booking_batch (
    ref_id       TEXT NOT NULL,
    pko_code     TEXT NOT NULL,
    event_status TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    generation   INT NOT NULL DEFAULT 0,
    PRIMARY KEY (ref_id, pko_code, event_status, generation),
    CONSTRAINT booking_batch_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code)
);

-- Immutable journal. A Storno or rebook mirror points at the line it mirrors; UNIQUE allows one mirror per line.
CREATE TABLE booking_tx (
    tx_id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ref_id            TEXT NOT NULL,
    pko_code          TEXT NOT NULL,
    event_status      TEXT NOT NULL,
    pos_id            TEXT NOT NULL,
    book_kind         TEXT NOT NULL,            -- incl. TOTAL (client total moved off the net position)
    booking_date      DATE NOT NULL,
    contractual_delta NUMERIC(21, 4) NOT NULL,
    actual_delta      NUMERIC(21, 4) NOT NULL,
    storno_of         BIGINT UNIQUE REFERENCES booking_tx (tx_id),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    generation        INT NOT NULL DEFAULT 0,
    FOREIGN KEY (pos_id, pko_code) REFERENCES position (pos_id, pko_code),
    CONSTRAINT booking_tx_batch_fk FOREIGN KEY (ref_id, pko_code, event_status, generation)
        REFERENCES booking_batch (ref_id, pko_code, event_status, generation)
);

CREATE INDEX booking_tx_ref ON booking_tx (ref_id);
CREATE INDEX booking_tx_pos_date ON booking_tx (pos_id, booking_date);

CREATE FUNCTION forbid_journal_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'booking_tx is append-only: use Storno instead of %', TG_OP;
END
$$;

CREATE TRIGGER booking_tx_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON booking_tx
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

-- What each event asked for, once per generation, so a rebook can post it again.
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
    amount    NUMERIC(21, 4) NOT NULL,
    PRIMARY KEY (event_id, book_kind)
);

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

-- Which instrument types each business type trades. A business type listed here needs an assetId from the master.
CREATE TABLE biz_type_instrument (
    biz_type        TEXT NOT NULL,
    instrument_type TEXT NOT NULL CHECK (instrument_type IN ('EQUITY', 'BOND', 'FUND', 'FUTURE', 'OPTION')),
    PRIMARY KEY (biz_type, instrument_type)
);

-- =====================================================================================
-- gl: balance structures, accounts and balancing rules (read-only view of positions)
-- =====================================================================================
\connect gl

-- BALSTRU: a GL structure reads one PKO on one balance basis.
CREATE TABLE balstru (
    balstru_id    TEXT PRIMARY KEY,
    name          TEXT NOT NULL,
    pko_code      TEXT NOT NULL,
    balance_basis TEXT NOT NULL CHECK (balance_basis IN ('CONTRACTUAL', 'ACTUAL'))
);

-- BALACC: chart of accounts per structure; codes are independent between structures.
-- cred_deb is the account's own balance side; OFF_BALANCE accounts form their own tree.
CREATE TABLE balacc (
    balstru_id TEXT NOT NULL REFERENCES balstru (balstru_id),
    balacc_id  TEXT NOT NULL,
    parent_id  TEXT,
    name       TEXT NOT NULL,
    node_type  TEXT NOT NULL CHECK (node_type IN ('OWNER', 'LEAF')),
    category   TEXT NOT NULL,
    cred_deb   CHAR(1) NOT NULL,
    closed     BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (balstru_id, balacc_id),
    FOREIGN KEY (balstru_id, parent_id) REFERENCES balacc (balstru_id, balacc_id),
    CONSTRAINT balacc_category_check CHECK (category IN ('ASSET', 'LIABILITY', 'PNL', 'OFF_BALANCE')),
    CONSTRAINT balacc_cred_deb_check CHECK (cred_deb IN ('C', 'D'))
);

-- A used account is closed, never deleted.
CREATE FUNCTION forbid_balacc_delete() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'balance accounts are closed, not deleted (%): set closed = true instead', TG_OP;
END
$$;

CREATE TRIGGER balacc_no_delete
    BEFORE DELETE OR TRUNCATE ON balacc
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_balacc_delete();

-- BALSTRU_RULE: maps an account (ledger container) or a position type to a leaf; account rules win.
-- balance_side drives the deposit <-> overdraft reclass.
CREATE TABLE balstru_rule (
    rule_id          INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    balstru_id       TEXT NOT NULL,
    pos_type         TEXT,
    balance_side     TEXT NOT NULL CHECK (balance_side IN ('ANY', 'DEBIT', 'CREDIT')),
    target_balacc_id TEXT NOT NULL,
    account_id       TEXT,
    FOREIGN KEY (balstru_id, target_balacc_id) REFERENCES balacc (balstru_id, balacc_id),
    CONSTRAINT balstru_rule_matches_something CHECK (account_id IS NOT NULL OR pos_type IS NOT NULL)
);
