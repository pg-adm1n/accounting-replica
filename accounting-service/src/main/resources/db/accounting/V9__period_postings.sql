INSERT INTO position_container(container_id,account_id,pos_type) VALUES
 ('LC/ACC_INTEREST','ACC_INTEREST','INTEREST_EXPENSE'),
 ('LC/ACC_RETAINED','ACC_RETAINED','RETAINED_EARNINGS');
INSERT INTO position(pos_id,account_id,pko_code,pos_type,asset,asset_kind,container_id)
SELECT p.pko_code||'/'||c.account_id||'/'||a.asset,c.account_id,p.pko_code,c.pos_type,a.asset,'CASH',c.container_id
FROM position_container c CROSS JOIN pko p CROSS JOIN asset_master a
WHERE a.asset_kind='CASH' AND (c.pos_type='RETAINED_EARNINGS'
 OR (c.pos_type='INTEREST_EXPENSE' AND a.asset='USD'));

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

-- A reversal of a future-value transaction cannot start accruing before the original.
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
