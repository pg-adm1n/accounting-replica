-- Position: one physical ledger row per (logical account, PKO). Balances are debit-positive.
CREATE TABLE position (
    pos_id              TEXT PRIMARY KEY,
    account_id          TEXT NOT NULL,
    pko_code            TEXT NOT NULL,
    pos_type            TEXT NOT NULL,          -- BANK_CASH | CLIENT_CASH | SETTLEMENT_SUSPENSE | FEE_INCOME
    currency            CHAR(3) NOT NULL DEFAULT 'USD',
    contractual_balance NUMERIC(19, 2) NOT NULL DEFAULT 0,   -- trade-date basis
    actual_balance      NUMERIC(19, 2) NOT NULL DEFAULT 0,   -- settlement-date basis
    version             BIGINT NOT NULL DEFAULT 0,
    UNIQUE (account_id, pko_code),
    UNIQUE (pos_id, pko_code)
);

-- Account determination for non-client roles.
CREATE TABLE system_account (
    role       TEXT PRIMARY KEY,
    account_id TEXT NOT NULL
);

-- Which PKOs book a given (business type, event status).
CREATE TABLE pko_routing (
    biz_type     TEXT NOT NULL,
    event_status TEXT NOT NULL,
    pko_code     TEXT NOT NULL,
    PRIMARY KEY (biz_type, event_status, pko_code)
);

CREATE TABLE booking_rule (
    rule_id             INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pko_code            TEXT NOT NULL,
    biz_type            TEXT NOT NULL,
    event_status        TEXT NOT NULL,
    book_kind           TEXT NOT NULL,          -- PRINCIPAL | FEE
    target_role         TEXT NOT NULL,          -- CLIENT_ACC | BANK_CASH | SETTLEMENT_SUSPENSE | FEE_INCOME
    side                TEXT NOT NULL CHECK (side IN ('DR', 'CR')),
    affects_contractual BOOLEAN NOT NULL,
    affects_actual      BOOLEAN NOT NULL
);

-- Idempotency claim: one batch per (order, PKO, event status).
CREATE TABLE booking_batch (
    ref_id       TEXT NOT NULL,
    pko_code     TEXT NOT NULL,
    event_status TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (ref_id, pko_code, event_status)
);

-- Immutable journal. A Storno line points at the line it mirrors; UNIQUE allows one Storno per line.
CREATE TABLE booking_tx (
    tx_id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ref_id            TEXT NOT NULL,
    pko_code          TEXT NOT NULL,
    event_status      TEXT NOT NULL,
    pos_id            TEXT NOT NULL,
    book_kind         TEXT NOT NULL,
    booking_date      DATE NOT NULL,
    contractual_delta NUMERIC(19, 2) NOT NULL,
    actual_delta      NUMERIC(19, 2) NOT NULL,
    storno_of         BIGINT UNIQUE REFERENCES booking_tx (tx_id),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (ref_id, pko_code, event_status) REFERENCES booking_batch (ref_id, pko_code, event_status),
    FOREIGN KEY (pos_id, pko_code) REFERENCES position (pos_id, pko_code)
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
