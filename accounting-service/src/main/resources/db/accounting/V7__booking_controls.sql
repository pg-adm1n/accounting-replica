-- Freeze the product side and leave only the counterpart assignment configurable.
-- Existing order_rule rows stay immutable, including those created before this migration.
CREATE TABLE primary_template AS SELECT * FROM booking_rule
 WHERE target_role IN ('CLIENT_ACC','CLIENT_DEPOT');
ALTER TABLE primary_template ADD PRIMARY KEY(rule_id);
ALTER TABLE primary_template ADD UNIQUE(pko_code,biz_type,event_status,book_kind);
ALTER TABLE primary_template ADD FOREIGN KEY(pko_code) REFERENCES pko;
CREATE TRIGGER protect_template BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON primary_template
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();

CREATE TABLE counterpart_rule AS SELECT * FROM booking_rule
 WHERE target_role NOT IN ('CLIENT_ACC','CLIENT_DEPOT');
ALTER TABLE counterpart_rule ADD PRIMARY KEY(rule_id);
ALTER TABLE counterpart_rule ADD FOREIGN KEY(pko_code) REFERENCES pko;
ALTER TABLE counterpart_rule ADD FOREIGN KEY(target_role) REFERENCES system_account(role);
ALTER TABLE counterpart_rule ALTER target_role SET NOT NULL;
CREATE FUNCTION guard_counterpart() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (to_jsonb(NEW)-'target_role') <> (to_jsonb(OLD)-'target_role')
        OR NEW.book_kind NOT IN ('FEE','TAX','EXTERNAL_FEE')
        OR NEW.target_role NOT IN ('FEE_INCOME','TAX_PAYABLE','EXTERNAL_PAYABLE') THEN
        RAISE EXCEPTION 'Only internal charge destinations can change';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER counter_update BEFORE UPDATE ON counterpart_rule FOR EACH ROW EXECUTE FUNCTION guard_counterpart();
CREATE TRIGGER counter_structure BEFORE INSERT OR DELETE OR TRUNCATE ON counterpart_rule
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE VIEW active_booking_rule AS SELECT * FROM primary_template UNION ALL SELECT * FROM counterpart_rule;
CREATE TRIGGER retired_rules BEFORE UPDATE OR DELETE OR TRUNCATE ON booking_rule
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
