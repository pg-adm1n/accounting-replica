-- PKO master data: every pko_code must name a known PKO, so a typo in routing or rules fails at write time
-- instead of at the first booking. booking_tx is covered through its FKs to booking_batch and position.
CREATE TABLE pko (
    pko_code TEXT PRIMARY KEY,
    name     TEXT NOT NULL
);

INSERT INTO pko (pko_code, name) VALUES
    ('IFRS_PKO',       'IFRS: trade date and settlement'),
    ('LOCAL_GAAP_PKO', 'Local GAAP: settlement only');

ALTER TABLE position      ADD CONSTRAINT position_pko_fk      FOREIGN KEY (pko_code) REFERENCES pko (pko_code);
ALTER TABLE pko_routing   ADD CONSTRAINT pko_routing_pko_fk   FOREIGN KEY (pko_code) REFERENCES pko (pko_code);
ALTER TABLE booking_rule  ADD CONSTRAINT booking_rule_pko_fk  FOREIGN KEY (pko_code) REFERENCES pko (pko_code);
ALTER TABLE booking_batch ADD CONSTRAINT booking_batch_pko_fk FOREIGN KEY (pko_code) REFERENCES pko (pko_code);
