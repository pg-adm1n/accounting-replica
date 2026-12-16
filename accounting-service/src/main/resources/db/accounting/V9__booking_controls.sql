-- Preserve the published rule tables. Their views expose the original names of the position API.
CREATE VIEW primary_template AS SELECT * FROM primary_rule;
CREATE TRIGGER protect_template BEFORE UPDATE OR DELETE OR TRUNCATE ON primary_rule
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE VIEW counterpart_rule AS SELECT rule_id,pko_code,biz_type,event_status,book_kind,
    dest_role AS target_role FROM booking_rule;
-- A fixed suspense counter wins over configuration. A missing counter remains visible for rejection.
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

-- A reopened snapshot remains readable by id. New queries only use active cutoffs.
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

INSERT INTO position_container(container_id,account_id,pos_type) VALUES
 ('LC/ACC_FX_PNL','ACC_FX_PNL','FX_PNL');
INSERT INTO position(pos_id,account_id,pko_code,pos_type,asset,asset_kind,container_id)
SELECT p.pko_code||'/ACC_FX_PNL/USD','ACC_FX_PNL',p.pko_code,'FX_PNL','USD','CASH','LC/ACC_FX_PNL'
FROM pko p;
CREATE TABLE fx_adjustment(
    snapshot_id bigint PRIMARY KEY REFERENCES position_snapshot,
    event_key text UNIQUE NOT NULL REFERENCES booking_event,
    contractual numeric NOT NULL, actual numeric NOT NULL
);
CREATE TRIGGER protect_adjustment BEFORE UPDATE OR DELETE OR TRUNCATE ON fx_adjustment
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

ALTER TABLE booking_event ADD COLUMN actor text;
CREATE TABLE order_required(ref_id text,book_kind text,PRIMARY KEY(ref_id,book_kind));
INSERT INTO order_required SELECT DISTINCT e.ref_id,k.book_kind FROM booking_event e
    JOIN required_book_kind k USING(biz_type);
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
