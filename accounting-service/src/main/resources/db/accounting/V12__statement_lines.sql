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

-- Recover only the latest recorded generation, without rewriting immutable legacy journals.
INSERT INTO order_generation
 SELECT ref_id,max(generation) FROM booking_batch GROUP BY ref_id;
INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,biz_type,
 client_account_id,depot_id,asset_id,currency,booking_date,recorded_at)
SELECT 'v6/'||e.event_id,e.ref_id,e.event_status,'V6',1,'unavailable',e.biz_type,
 e.client_account_id,e.depot_id,e.asset_id,'USD',min(t.booking_date),min(t.created_at)
FROM original_booking_event e JOIN order_generation g USING(ref_id,generation)
 JOIN booking_tx t USING(ref_id,generation,event_status)
GROUP BY e.event_id;
INSERT INTO event_component SELECT 'v6/'||a.event_id,a.book_kind,a.amount FROM booking_event_amount a
 JOIN booking_event e ON e.event_key='v6/'||a.event_id;
INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,biz_type,
 client_account_id,currency,booking_date)
SELECT DISTINCT ON (t.ref_id) 'v6/reverse/'||t.tx_id,t.ref_id,'REVERSED','V6',1,'unavailable',
 e.biz_type,e.client_account_id,'USD',t.booking_date FROM booking_tx t
 JOIN booking_event e USING(ref_id) WHERE t.event_status='REVERSED' ORDER BY t.ref_id,t.tx_id;
INSERT INTO order_required SELECT DISTINCT e.ref_id,k.book_kind FROM booking_event e
 JOIN required_book_kind k USING(biz_type);
INSERT INTO order_rule
SELECT DISTINCT e.ref_id,r.pko_code,r.event_status,r.rule_id,r.book_kind,r.target_role,a.account_id,
 r.side,r.affects_contractual,r.affects_actual,g.generation
FROM booking_event e JOIN order_generation g USING(ref_id) JOIN pko_routing route ON route.biz_type=e.biz_type
 JOIN active_booking_rule r ON r.biz_type=e.biz_type AND r.event_status=route.event_status AND r.pko_code=route.pko_code
 LEFT JOIN system_account a ON a.role=r.target_role;
CREATE VIEW current_order_rule AS SELECT r.* FROM order_rule r LEFT JOIN order_generation g USING(ref_id)
 WHERE r.generation=coalesce(g.generation,0);
CREATE VIEW effective_tx AS SELECT t.*, coalesce(nullif(t.event_key,''),'v6/'||o.event_id) AS effective_key
 FROM booking_tx t LEFT JOIN original_booking_event o ON t.event_key='' AND o.ref_id=t.ref_id
 AND o.generation=t.generation AND o.event_status=t.event_status;
CREATE INDEX tx_order_generation ON booking_tx(ref_id,generation,event_status);

-- Backfill net detail and sweeps from V5/V6 lines for the live generation.
-- Ignore all reversed or superseded batches.
INSERT INTO position_net(event_key,pko_code,pos_id,asset,book_kind,contractual_delta,actual_delta)
SELECT t.effective_key,t.pko_code,client.pos_id,p.asset,
       CASE WHEN t.book_kind='TOTAL' THEN 'SWEEP' ELSE t.book_kind END,
       sum(t.contractual_delta),sum(t.actual_delta)
FROM effective_tx t JOIN booking_event e ON e.event_key=t.effective_key
 JOIN position p ON p.pos_id=t.pos_id AND p.pos_type='NET'
 JOIN position client ON client.account_id=e.client_account_id AND client.asset=p.asset
       AND client.pko_code=t.pko_code AND client.pos_type='CLIENT_CASH'
WHERE t.event_key='' AND t.storno_of IS NULL
  AND NOT EXISTS (SELECT FROM booking_tx r WHERE r.storno_of=t.tx_id)
GROUP BY t.effective_key,t.pko_code,client.pos_id,p.asset,t.book_kind;
