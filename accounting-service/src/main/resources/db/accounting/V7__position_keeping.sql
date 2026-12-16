-- An empty key denotes a pre-V7 batch. Never infer missing order terms from old lines.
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

-- Each component is an independent obligation. The PKOs consume the same event.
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
INSERT INTO asset_master(asset,asset_kind,decimals) VALUES
 ('USD','CASH',2),('EUR','CASH',2),('CHF','CASH',2),('JPY','CASH',0),
 ('US5949181045','SECURITY',8);
INSERT INTO security(asset_id,name,instrument_type) VALUES ('US5949181045','Sample equity 2','EQUITY')
 ON CONFLICT DO NOTHING;
INSERT INTO asset_master(asset,asset_kind,decimals)
SELECT asset_id,'SECURITY',CASE instrument_type WHEN 'EQUITY' THEN 8 WHEN 'FUND' THEN 4
 WHEN 'BOND' THEN 4 ELSE 0 END FROM security ON CONFLICT DO NOTHING;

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
INSERT INTO position_container(container_id,account_id,pos_type,owner_id)
SELECT DISTINCT 'LC/'||account_id,account_id,pos_type,
       CASE WHEN pos_type='CLIENT_CASH' THEN account_id END FROM position WHERE asset_kind='CASH';
INSERT INTO position_container(container_id,account_id,pos_type,owner_id) VALUES
 ('LC/DEP_CLIENT_A','DEP_CLIENT_A','CLIENT_SECURITIES','ACC_CLIENT_A'),
 ('LC/DEP_CLIENT_B','DEP_CLIENT_B','CLIENT_SECURITIES','ACC_CLIENT_B'),
 ('LC/DEP_CLIENT_C','DEP_CLIENT_C','CLIENT_SECURITIES','ACC_CLIENT_C'),
 ('LC/DEP_CCP','DEP_CCP','CLEARING_CONTRACTS',NULL),
 ('LC/DEP_CUSTODIAN','DEP_CUSTODIAN','CUSTODY_SECURITIES',NULL),
 ('LC/ACC_TAX','ACC_TAX','TAX_PAYABLE',NULL),
 ('LC/ACC_EXTERNAL','ACC_EXTERNAL','EXTERNAL_PAYABLE',NULL),
 ('LC/ACC_FX','ACC_FX','FX_CLEARING',NULL);
INSERT INTO system_account VALUES ('TAX_PAYABLE','ACC_TAX'),('EXTERNAL_PAYABLE','ACC_EXTERNAL'),('FX_CLEARING','ACC_FX');
ALTER TABLE pko ADD COLUMN ledger_id text;
UPDATE pko SET ledger_id=pko_code;
ALTER TABLE pko ALTER ledger_id SET NOT NULL;
ALTER TABLE pko ALTER ledger_id SET DEFAULT 'DEFAULT';
ALTER TABLE position ADD COLUMN container_id text REFERENCES position_container;
UPDATE position p SET container_id=c.container_id FROM position_container c
    WHERE c.account_id=p.account_id AND c.pos_type=p.pos_type;
-- Keep the immutable V5/V6 journal intact. Only recorded request data can be restored.
CREATE VIEW legacy_orders_for_review AS
 SELECT DISTINCT b.ref_id FROM booking_batch b WHERE b.event_key=''
 AND b.event_status NOT IN ('REBOOKED','REVERSED') AND NOT EXISTS (
   SELECT FROM original_booking_event e WHERE e.ref_id=b.ref_id AND e.generation=b.generation
   AND e.event_status=b.event_status);
INSERT INTO required_book_kind VALUES ('FX_SPOT','PRINCIPAL'),('FX_SPOT','COUNTER');
INSERT INTO pko_routing SELECT 'FX_SPOT','BOOKED',pko_code FROM pko_routing WHERE biz_type='DEPOSIT';
INSERT INTO primary_rule(pko_code,biz_type,event_status,book_kind,target_role,side,affects_contractual,affects_actual)
SELECT pko_code,'FX_SPOT','BOOKED',k,'CLIENT_ACC',side,true,true FROM pko_routing
 CROSS JOIN (VALUES ('PRINCIPAL','DR'),('COUNTER','CR')) AS fx(k,side)
 WHERE biz_type='FX_SPOT';
INSERT INTO booking_rule(pko_code,biz_type,event_status,book_kind,dest_role)
 SELECT pko_code,'FX_SPOT','BOOKED',book_kind,'FX_CLEARING' FROM primary_rule WHERE biz_type='FX_SPOT';
INSERT INTO primary_rule(pko_code,biz_type,event_status,book_kind,target_role,side,affects_contractual,affects_actual)
SELECT pko_code,biz_type,event_status,k,target_role,side,affects_contractual,affects_actual
 FROM primary_rule CROSS JOIN (VALUES ('TAX'),('EXTERNAL_FEE')) AS fees(k) WHERE book_kind='FEE';
INSERT INTO booking_rule(pko_code,biz_type,event_status,book_kind,dest_role)
SELECT pko_code,biz_type,event_status,k,role FROM booking_rule
 CROSS JOIN (VALUES ('TAX','TAX_PAYABLE'),('EXTERNAL_FEE','EXTERNAL_PAYABLE')) AS fees(k,role)
 WHERE book_kind='FEE';

-- Cash detail enters the event's net position. A single sweep transfers it to the client.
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
