-- Consolidated DDL: the final schema of both databases after every Flyway migration
-- (accounting V1–V12, gl V1–V8). Reference only, schema without seed data.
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
-- asset is a currency (CASH, precision by asset) or a security id (SECURITY, in quantities, precision by asset).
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

-- V7__position_keeping.sql

ALTER TABLE booking_tx DROP CONSTRAINT booking_tx_batch_fk;

ALTER TABLE booking_batch DROP CONSTRAINT booking_batch_pkey;

ALTER TABLE booking_batch ADD COLUMN event_key text NOT NULL DEFAULT '';

ALTER TABLE booking_tx ADD COLUMN event_key text NOT NULL DEFAULT '';

ALTER TABLE booking_batch ADD PRIMARY KEY (ref_id,pko_code,event_status,generation,event_key);

ALTER TABLE booking_tx ADD FOREIGN KEY (ref_id,pko_code,event_status,generation,event_key)
    REFERENCES booking_batch(ref_id,pko_code,event_status,generation,event_key);

ALTER TABLE booking_event RENAME TO original_booking_event;

CREATE TABLE booking_event (
    event_key text PRIMARY KEY,
    ref_id text NOT NULL,
    event_status text NOT NULL,
    source text NOT NULL,
    event_id text,
    event_version bigint NOT NULL CHECK (event_version > 0),
    payload_hash text NOT NULL,
    biz_type text NOT NULL,
    client_account_id text NOT NULL,
    depot_id text,
    asset_id text,
    currency text NOT NULL,
    counter_currency text,
    booking_date date NOT NULL,
    due_date date,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (source,event_id)
);

CREATE INDEX event_order ON booking_event(ref_id,booking_date);

CREATE TABLE event_component (
    event_key text REFERENCES booking_event,
    book_kind text,
    amount numeric(29,12) NOT NULL CHECK (amount > 0),
    PRIMARY KEY(event_key,book_kind)
);

CREATE TRIGGER immutable_event BEFORE UPDATE OR DELETE OR TRUNCATE ON booking_event
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER immutable_component BEFORE UPDATE OR DELETE OR TRUNCATE ON event_component
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE FUNCTION open_items_at(cutoff date)
RETURNS TABLE(ref_id text,client_account_id text,depot_id text,due_date date,book_kind text,
              asset text,agreed numeric,settled numeric,remaining numeric)
LANGUAGE sql STABLE AS $$

SELECT e.ref_id, e.client_account_id, e.depot_id, e.due_date, c.book_kind,
       CASE WHEN c.book_kind='QUANTITY' THEN e.asset_id ELSE e.currency END AS asset,
       sum(c.amount) FILTER (WHERE e.event_status='TEMP_BOOKED') AS agreed,
       coalesce(sum(c.amount) FILTER (WHERE e.event_status='BOOKED'),0) AS settled,
       sum(CASE WHEN e.event_status='TEMP_BOOKED' THEN c.amount ELSE -c.amount END) AS remaining
FROM booking_event e JOIN event_component c USING(event_key)
WHERE e.booking_date<=cutoff AND e.event_status IN ('TEMP_BOOKED','BOOKED') AND e.biz_type IN ('WIRE_OUT','SEC_BUY','SEC_SELL')
  AND NOT EXISTS (SELECT FROM booking_event r WHERE r.ref_id=e.ref_id AND r.event_status='REVERSED' AND r.booking_date<=cutoff)
GROUP BY e.ref_id,e.client_account_id,e.depot_id,e.due_date,c.book_kind,e.asset_id,e.currency;
$$;

CREATE VIEW position_open_item AS SELECT * FROM open_items_at('infinity');

ALTER TABLE position DROP CONSTRAINT position_cash_is_usd;

ALTER TABLE position ALTER contractual_balance TYPE numeric(29,12), ALTER actual_balance TYPE numeric(29,12);

ALTER TABLE booking_tx ALTER contractual_delta TYPE numeric(29,12), ALTER actual_delta TYPE numeric(29,12);

CREATE TABLE asset_master (
    asset text PRIMARY KEY,
    asset_kind text NOT NULL CHECK (asset_kind IN ('SECURITY','CASH')),
    decimals int NOT NULL CHECK (decimals BETWEEN 0 AND 12),
    valid_from date NOT NULL DEFAULT '2000-01-01',
    valid_to date,
    CHECK (valid_to IS NULL OR valid_to >= valid_from)
);

CREATE TABLE position_container (
    container_id text PRIMARY KEY,
    account_id text NOT NULL UNIQUE,
    pos_type text NOT NULL,
    owner_id text,
    entity text NOT NULL DEFAULT 'BANK',
    business_unit text NOT NULL DEFAULT 'RETAIL',
    valid_from date NOT NULL DEFAULT '2000-01-01',
    valid_to date,
    CHECK (valid_to IS NULL OR valid_to >= valid_from)
);

ALTER TABLE pko ADD COLUMN ledger_id text;

ALTER TABLE pko ALTER ledger_id SET NOT NULL;

ALTER TABLE pko ALTER ledger_id SET DEFAULT 'DEFAULT';

ALTER TABLE position ADD COLUMN container_id text REFERENCES position_container;

CREATE VIEW legacy_orders_for_review AS
 SELECT DISTINCT b.ref_id FROM booking_batch b WHERE b.event_key=''
 AND b.event_status NOT IN ('REBOOKED','REVERSED') AND NOT EXISTS (
   SELECT FROM original_booking_event e WHERE e.ref_id=b.ref_id AND e.generation=b.generation
   AND e.event_status=b.event_status);

CREATE TABLE position_net (
    event_key text REFERENCES booking_event,
    pko_code text REFERENCES pko,
    pos_id text REFERENCES position,
    asset text NOT NULL,
    book_kind text,
    contractual_delta numeric(29,12) NOT NULL,
    actual_delta numeric(29,12) NOT NULL,
    PRIMARY KEY(event_key,pko_code,pos_id,book_kind)
);

CREATE TRIGGER immutable_net BEFORE UPDATE OR DELETE OR TRUNCATE ON position_net
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

-- V8__position_reports.sql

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

-- V9__booking_controls.sql

CREATE VIEW primary_template AS SELECT * FROM primary_rule;

CREATE TRIGGER protect_template BEFORE UPDATE OR DELETE OR TRUNCATE ON primary_rule
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE VIEW counterpart_rule AS SELECT rule_id,pko_code,biz_type,event_status,book_kind,
    dest_role AS target_role FROM booking_rule;

CREATE VIEW active_booking_rule AS
 SELECT p.rule_id*2 AS rule_id,p.pko_code,p.biz_type,p.event_status,p.book_kind,p.target_role,p.side,
        p.affects_contractual,p.affects_actual FROM primary_rule p
 UNION ALL
 SELECT p.rule_id*2+1,p.pko_code,p.biz_type,p.event_status,p.book_kind,
        coalesce(p.counter_role,b.dest_role,'MISSING'),CASE p.side WHEN 'DR' THEN 'CR' ELSE 'DR' END,
        p.affects_contractual,p.affects_actual
 FROM primary_rule p LEFT JOIN booking_rule b USING(pko_code,biz_type,event_status,book_kind);

CREATE TABLE order_generation (
    ref_id text PRIMARY KEY, generation int NOT NULL CHECK(generation>=0)
);

CREATE TABLE replay_event (
    event_key text PRIMARY KEY, original_key text NOT NULL REFERENCES booking_event,
    generation int NOT NULL, UNIQUE(original_key,generation)
);

CREATE TRIGGER immutable_replay BEFORE UPDATE OR DELETE OR TRUNCATE ON replay_event
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

ALTER TABLE booking_event ADD COLUMN trade_date date, ADD COLUMN settlement_date date,
    ADD COLUMN value_date date, ADD COLUMN sequenced boolean DEFAULT false NOT NULL;

CREATE TABLE replacement_order(
    original text PRIMARY KEY, replacement text UNIQUE NOT NULL, reason text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(), CHECK(original<>replacement)
);

CREATE TRIGGER protect_replacement BEFORE UPDATE OR DELETE OR TRUNCATE ON replacement_order
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

ALTER TABLE position ADD COLUMN state text NOT NULL DEFAULT 'ACTIVE'
    CHECK(state IN ('ACTIVE','FROZEN','INACTIVE','CLOSED'));

CREATE TABLE position_transition (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pos_id text NOT NULL REFERENCES position, old_state text, new_state text NOT NULL,
    reason text NOT NULL, actor text NOT NULL, recorded_at timestamptz NOT NULL DEFAULT now()
);

CREATE TRIGGER protect_state_history BEFORE UPDATE OR DELETE OR TRUNCATE ON position_transition
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

ALTER TABLE position_snapshot DROP CONSTRAINT position_snapshot_pko_code_as_of_key;

CREATE TABLE snapshot_reopen (
    snapshot_id bigint PRIMARY KEY REFERENCES position_snapshot,
    maker text NOT NULL, checker text NOT NULL, reason text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(), CHECK(maker<>checker)
);

CREATE TRIGGER immutable_reopen BEFORE UPDATE OR DELETE OR TRUNCATE ON snapshot_reopen
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE VIEW active_snapshot AS SELECT * FROM position_snapshot s
    WHERE NOT EXISTS (SELECT FROM snapshot_reopen r WHERE r.snapshot_id=s.snapshot_id);

CREATE INDEX snapshot_cutoff ON position_snapshot(pko_code,as_of DESC);

CREATE TABLE statement_run (
    run_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pko_code text NOT NULL REFERENCES pko, as_of date NOT NULL, source text NOT NULL,
    statement jsonb NOT NULL, recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE statement_difference (
    run_id bigint REFERENCES statement_run, pos_id text, internal numeric, external numeric,
    PRIMARY KEY(run_id,pos_id)
);

CREATE TABLE period_close (
    snapshot_id bigint PRIMARY KEY REFERENCES position_snapshot, run_id bigint NOT NULL REFERENCES statement_run,
    actor text NOT NULL, recorded_at timestamptz NOT NULL DEFAULT now()
);

CREATE TRIGGER protect_statement BEFORE UPDATE OR DELETE OR TRUNCATE ON statement_run
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER protect_difference BEFORE UPDATE OR DELETE OR TRUNCATE ON statement_difference
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER protect_close BEFORE UPDATE OR DELETE OR TRUNCATE ON period_close
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TABLE fx_adjustment(
    snapshot_id bigint PRIMARY KEY REFERENCES position_snapshot,
    event_key text UNIQUE NOT NULL REFERENCES booking_event,
    contractual numeric NOT NULL, actual numeric NOT NULL
);

CREATE TRIGGER protect_adjustment BEFORE UPDATE OR DELETE OR TRUNCATE ON fx_adjustment
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

ALTER TABLE booking_event ADD COLUMN actor text;

CREATE TABLE order_required(ref_id text,book_kind text,PRIMARY KEY(ref_id,book_kind));

CREATE TRIGGER protect_required BEFORE UPDATE OR DELETE OR TRUNCATE ON order_required
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TABLE reopen_request (
    request_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    snapshot_id bigint NOT NULL REFERENCES position_snapshot,
    maker text NOT NULL, reason text NOT NULL, requested_at timestamptz DEFAULT now()
);

CREATE TRIGGER protect_request BEFORE UPDATE OR DELETE OR TRUNCATE ON reopen_request
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TABLE rebook_request (
    ref_id text NOT NULL, component text NOT NULL, target_role text NOT NULL,
    effective date NOT NULL, maker text NOT NULL, reason text NOT NULL,
    preview_hash text NOT NULL, PRIMARY KEY(ref_id,component,target_role,effective,maker,reason)
);

-- V10__fee_schedule.sql

CREATE TABLE fee_schedule (
    schedule text PRIMARY KEY,
    biz_type text NOT NULL,
    currency text NOT NULL REFERENCES asset_master,
    effective date NOT NULL,
    rate numeric(15,10) NOT NULL CHECK(rate>=0),
    fixed numeric(20,8) NOT NULL,
    minimum numeric(20,8) NOT NULL CHECK(minimum>=0),
    maximum numeric(20,8) NOT NULL CHECK(maximum>=minimum)
);

CREATE TRIGGER immutable_fee_schedule BEFORE UPDATE OR DELETE OR TRUNCATE ON fee_schedule
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

ALTER TABLE booking_event ADD COLUMN fee_schedule text REFERENCES fee_schedule;

CREATE TRIGGER immutable_rebook_request BEFORE UPDATE OR DELETE OR TRUNCATE ON rebook_request
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE INDEX booking_tx_event_key ON booking_tx(event_key);

CREATE INDEX booking_event_security ON booking_event(depot_id,asset_id);

CREATE INDEX booking_event_ref_status ON booking_event(ref_id,event_status);

-- V11__period_postings.sql

CREATE TABLE non_business_day (
    holiday date PRIMARY KEY,
    reason text NOT NULL
);

CREATE TABLE cash_plan (
    plan_id text PRIMARY KEY,
    pos_id text NOT NULL REFERENCES position,
    kind text NOT NULL CHECK (kind IN ('PERIODIC','DEFERRED','INTEREST')),
    starts date NOT NULL,
    ends date NOT NULL CHECK (ends>=starts),
    interval_months int,
    fee numeric(19,2),
    annual_rate numeric(15,12),
    basis text,
    trade_ref text,
    actor text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (kind<>'INTEREST' OR (annual_rate>0 AND basis IN ('ACT_365','ACT_360','ACT_ACT'))),
    CHECK (kind='INTEREST' OR fee>0),
    UNIQUE (pos_id,trade_ref)
);

CREATE TABLE plan_cancellation (
    plan_id text PRIMARY KEY REFERENCES cash_plan,
    effective date NOT NULL,
    actor text NOT NULL,
    reason text NOT NULL
);

CREATE TABLE period_posting (
    snapshot_id bigint REFERENCES position_snapshot,
    sequence_no int NOT NULL,
    plan_id text REFERENCES cash_plan,
    kind text NOT NULL,
    start_day date NOT NULL,
    end_day date NOT NULL,
    asset text NOT NULL,
    source_pos text NOT NULL REFERENCES position,
    destination_pos text NOT NULL REFERENCES position,
    contractual numeric NOT NULL,
    actual numeric NOT NULL,
    event_key text UNIQUE REFERENCES booking_event,
    PRIMARY KEY(snapshot_id,sequence_no)
);

CREATE VIEW active_posting AS
SELECT p.*,s.pko_code FROM period_posting p JOIN active_snapshot s USING(snapshot_id);

CREATE TABLE close_job (
    run_id bigint PRIMARY KEY REFERENCES statement_run,
    requested_by text NOT NULL,
    attempts int NOT NULL DEFAULT 0,
    status text NOT NULL DEFAULT 'QUEUED' CHECK(status IN ('QUEUED','FAILED','DONE')),
    last_attempt timestamptz,
    snapshot_id bigint REFERENCES position_snapshot,
    failure text
);

CREATE TRIGGER immutable_plan BEFORE UPDATE OR DELETE OR TRUNCATE ON cash_plan
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER immutable_cancel BEFORE UPDATE OR DELETE OR TRUNCATE ON plan_cancellation
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER immutable_posting BEFORE UPDATE OR DELETE OR TRUNCATE ON period_posting
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE VIEW value_movement AS
SELECT t.pos_id,t.tx_id,t.booking_date,t.actual_delta,
    greatest(coalesce(e.value_date,t.booking_date),original.value_date) AS effective
FROM booking_tx t LEFT JOIN booking_event e ON e.event_key=t.event_key
LEFT JOIN booking_tx prior ON prior.tx_id=t.storno_of
LEFT JOIN booking_event original ON original.event_key=prior.event_key
WHERE t.actual_delta<>0 AND t.book_kind<>'INTEREST';

CREATE FUNCTION following_business_day(d date) RETURNS date LANGUAGE plpgsql STABLE AS $$
BEGIN
    WHILE extract(isodow FROM d)>5 OR EXISTS (SELECT FROM non_business_day WHERE holiday=d) LOOP
        d := d+1;
    END LOOP;
    RETURN d;
END $$;

-- V12__statement_lines.sql

CREATE TABLE statement_window (
    run_id bigint PRIMARY KEY REFERENCES statement_run,
    from_day date NOT NULL
);

CREATE TABLE statement_line (
    run_id bigint REFERENCES statement_window,
    line_id text,
    tx_id bigint NOT NULL,
    pos_id text NOT NULL,
    asset text NOT NULL,
    movement numeric NOT NULL,
    value_day date NOT NULL,
    PRIMARY KEY(run_id,line_id)
);

CREATE INDEX statement_line_tx ON statement_line(run_id,tx_id);

CREATE TABLE reconciliation_case (
    case_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id bigint NOT NULL REFERENCES statement_run,
    tx_id bigint,
    pos_id text NOT NULL,
    problem text NOT NULL,
    internal numeric,
    external numeric,
    opened_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE case_action (
    action_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    case_id bigint REFERENCES reconciliation_case,
    actor text NOT NULL, owner_name text NOT NULL, note text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE VIEW reconciliation_queue AS
SELECT c.*,r.as_of,r.pko_code,a.owner_name,a.note,
    (SELECT min(n.run_id) FROM statement_run n
      WHERE n.run_id>c.run_id AND n.pko_code=r.pko_code AND n.as_of=r.as_of
        AND NOT EXISTS(SELECT FROM reconciliation_case x WHERE x.run_id=n.run_id)
        AND NOT EXISTS(SELECT FROM statement_difference d WHERE d.run_id=n.run_id)
        AND (c.tx_id IS NULL OR EXISTS(SELECT FROM statement_window w WHERE w.run_id=n.run_id))) AS cleared_by
FROM reconciliation_case c JOIN statement_run r USING(run_id)
LEFT JOIN LATERAL (SELECT owner_name,note FROM case_action WHERE case_id=c.case_id
                   ORDER BY action_id DESC LIMIT 1) a ON true;

CREATE TRIGGER immutable_window BEFORE UPDATE OR DELETE OR TRUNCATE ON statement_window
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER immutable_line BEFORE UPDATE OR DELETE OR TRUNCATE ON statement_line
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER immutable_case BEFORE UPDATE OR DELETE OR TRUNCATE ON reconciliation_case
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TRIGGER immutable_action BEFORE UPDATE OR DELETE OR TRUNCATE ON case_action
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE VIEW current_order_rule AS SELECT r.* FROM order_rule r LEFT JOIN order_generation g USING(ref_id)
 WHERE r.generation=coalesce(g.generation,0);

CREATE VIEW effective_tx AS SELECT t.*, coalesce(nullif(t.event_key,''),'v6/'||o.event_id) AS effective_key
 FROM booking_tx t LEFT JOIN original_booking_event o ON t.event_key='' AND o.ref_id=t.ref_id
 AND o.generation=t.generation AND o.event_status=t.event_status;

CREATE INDEX tx_order_generation ON booking_tx(ref_id,generation,event_status);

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

-- V5__position_containers.sql

ALTER TABLE balstru_rule ADD COLUMN container_id text;

-- V6__fx_income.sql

-- V7__frozen_reports.sql

CREATE TABLE frozen_report (
    report_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    balstru_id text NOT NULL,
    snapshot_id bigint NOT NULL,
    as_of date NOT NULL,
    payload text NOT NULL,
    actor text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (balstru_id,snapshot_id)
);

CREATE FUNCTION protect_frozen_report() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Published GL reports are immutable';
END $$;

CREATE TRIGGER immutable_report BEFORE UPDATE OR DELETE OR TRUNCATE ON frozen_report
    FOR EACH STATEMENT EXECUTE FUNCTION protect_frozen_report();

-- V8__interest_and_equity.sql

ALTER TABLE balacc DROP CONSTRAINT balacc_category_check;

ALTER TABLE balacc ADD CONSTRAINT balacc_category_check CHECK(category IN ('ASSET','LIABILITY','PNL','EQUITY','OFF_BALANCE'));
