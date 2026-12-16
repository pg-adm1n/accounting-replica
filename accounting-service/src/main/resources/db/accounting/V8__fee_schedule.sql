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
INSERT INTO fee_schedule VALUES
 ('BUY_USD_1','SEC_BUY','USD','2000-01-01',0.002,0,0,15),
 ('SELL_USD_1','SEC_SELL','USD','2000-01-01',0.002,0,0,15);
CREATE TRIGGER immutable_fee_schedule BEFORE UPDATE OR DELETE OR TRUNCATE ON fee_schedule
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
ALTER TABLE booking_event ADD COLUMN fee_schedule text REFERENCES fee_schedule;
CREATE TRIGGER immutable_rebook_request BEFORE UPDATE OR DELETE OR TRUNCATE ON rebook_request
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE INDEX booking_tx_event_key ON booking_tx(event_key);
CREATE INDEX booking_event_security ON booking_event(depot_id,asset_id);
CREATE INDEX booking_event_ref_status ON booking_event(ref_id,event_status);
