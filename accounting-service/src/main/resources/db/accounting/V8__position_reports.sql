CREATE TABLE market_quote (
    asset text REFERENCES asset_master,
    price_date date,
    price numeric(30,12) NOT NULL CHECK(price>0),
    price_currency text REFERENCES asset_master NOT NULL,
    source text NOT NULL,
    PRIMARY KEY(asset,price_date)
);
CREATE TRIGGER immutable_quote BEFORE UPDATE OR DELETE OR TRUNCATE ON market_quote
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TABLE position_snapshot (
    snapshot_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pko_code text NOT NULL REFERENCES pko,
    as_of date NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (pko_code,as_of)
);
CREATE TABLE position_pillar (
    snapshot_id bigint REFERENCES position_snapshot,
    pos_id text REFERENCES position,
    contractual numeric NOT NULL,
    actual numeric NOT NULL,
    PRIMARY KEY(snapshot_id,pos_id)
);
CREATE TRIGGER immutable_pillar BEFORE UPDATE OR DELETE OR TRUNCATE ON position_pillar
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE TRIGGER immutable_snapshot BEFORE UPDATE OR DELETE OR TRUNCATE ON position_snapshot
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

-- Snapshot both stages on the first event. Unsettled contracts keep the agreed routing.
CREATE TABLE order_rule (
    ref_id text NOT NULL,
    pko_code text REFERENCES pko,
    event_status text NOT NULL,
    rule_id int NOT NULL,
    book_kind text NOT NULL,
    target_role text NOT NULL,
    target_account text,
    side text NOT NULL,
    affects_contractual boolean NOT NULL,
    affects_actual boolean NOT NULL,
    generation int NOT NULL DEFAULT 0,
    PRIMARY KEY(ref_id,generation,rule_id)
);
CREATE TRIGGER immutable_order_rule BEFORE UPDATE OR DELETE OR TRUNCATE ON order_rule
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TABLE position_rebook (
    original_tx bigint PRIMARY KEY REFERENCES booking_tx,
    offset_tx bigint UNIQUE NOT NULL REFERENCES booking_tx,
    replacement_tx bigint UNIQUE NOT NULL REFERENCES booking_tx,
    maker text NOT NULL,
    checker text NOT NULL CHECK (checker<>maker),
    reason text NOT NULL
);
CREATE TRIGGER immutable_rebook BEFORE UPDATE OR DELETE OR TRUNCATE ON position_rebook
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

-- Ensure internal destinations exist for charge corrections before the first transaction.
INSERT INTO position(pos_id,account_id,pko_code,pos_type,asset,asset_kind,container_id)
SELECT p.pko_code||'/'||c.account_id||'/'||a.asset,c.account_id,p.pko_code,c.pos_type,a.asset,a.asset_kind,c.container_id
FROM position_container c CROSS JOIN pko p CROSS JOIN asset_master a
WHERE c.pos_type IN ('TAX_PAYABLE','EXTERNAL_PAYABLE','FEE_INCOME','FX_CLEARING') AND a.asset_kind='CASH'
ON CONFLICT(account_id,asset,pko_code) DO NOTHING;

-- Valuations are immutable observations, tied to the frozen actual quantities.
CREATE TABLE position_valuation (
    snapshot_id bigint,
    pos_id text,
    method text CHECK (method IN ('FIFO','AVERAGE')),
    price numeric NOT NULL,
    price_currency text NOT NULL,
    fx_rate numeric NOT NULL,
    market_value_usd numeric NOT NULL,
    cost_usd numeric,
    unrealized_usd numeric,
    PRIMARY KEY(snapshot_id,pos_id,method),
    FOREIGN KEY(snapshot_id,pos_id) REFERENCES position_pillar
);
CREATE TRIGGER immutable_valuation BEFORE UPDATE OR DELETE OR TRUNCATE ON position_valuation
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
