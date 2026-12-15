-- Each balance account carries its own balance side: D for assets and expenses, C for liabilities and income.
-- Presentation follows this flag, not the category, so an expense account under a P&L owner shows correctly.
ALTER TABLE balacc ADD COLUMN cred_deb CHAR(1);
UPDATE balacc SET cred_deb = CASE WHEN category = 'ASSET' THEN 'D' ELSE 'C' END;
ALTER TABLE balacc ALTER COLUMN cred_deb SET NOT NULL;
ALTER TABLE balacc ADD CONSTRAINT balacc_cred_deb_check CHECK (cred_deb IN ('C', 'D'));

-- Off-balance section: custody holdings, kept in quantities and checked apart from the balance sheet.
ALTER TABLE balacc DROP CONSTRAINT balacc_category_check;
ALTER TABLE balacc ADD CONSTRAINT balacc_category_check CHECK (category IN ('ASSET', 'LIABILITY', 'PNL', 'OFF_BALANCE'));

-- A used account is closed, never deleted. Positions mapped to a closed account show up as unmapped.
ALTER TABLE balacc ADD COLUMN closed BOOLEAN NOT NULL DEFAULT FALSE;

CREATE FUNCTION forbid_balacc_delete() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'balance accounts are closed, not deleted (%): set closed = true instead', TG_OP;
END
$$;

CREATE TRIGGER balacc_no_delete
    BEFORE DELETE OR TRUNCATE ON balacc
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_balacc_delete();

-- Ledger containers: a rule may name the account (container) it maps. Account rules win over pos_type rules.
ALTER TABLE balstru_rule ADD COLUMN account_id TEXT;
ALTER TABLE balstru_rule ALTER COLUMN pos_type DROP NOT NULL;
ALTER TABLE balstru_rule ADD CONSTRAINT balstru_rule_matches_something CHECK (account_id IS NOT NULL OR pos_type IS NOT NULL);

-- The bank's own accounts are ledger containers, each mapped to its leaf by account.
DELETE FROM balstru_rule WHERE pos_type IN ('BANK_CASH', 'SETTLEMENT_SUSPENSE', 'FEE_INCOME');

INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category, cred_deb) VALUES
    ('IFRS_BS_PNL',  '4020', '4000', '证券佣金收入',         'LEAF',  'PNL',         'C'),
    ('IFRS_BS_PNL',  '9000', NULL,   '表外：托管证券（数量）', 'OWNER', 'OFF_BALANCE', 'D'),
    ('IFRS_BS_PNL',  '9010', '9000', '存放托管行证券',       'LEAF',  'OFF_BALANCE', 'D'),
    ('IFRS_BS_PNL',  '9020', '9000', '客户托管证券',         'LEAF',  'OFF_BALANCE', 'C'),
    ('LGAAP_BS_PNL', 'P200', 'P000', '证券佣金收入',         'LEAF',  'PNL',         'C'),
    ('LGAAP_BS_PNL', 'O000', NULL,   '表外：托管证券（数量）', 'OWNER', 'OFF_BALANCE', 'D'),
    ('LGAAP_BS_PNL', 'O100', 'O000', '存放托管行证券',       'LEAF',  'OFF_BALANCE', 'D'),
    ('LGAAP_BS_PNL', 'O200', 'O000', '客户托管证券',         'LEAF',  'OFF_BALANCE', 'C');

INSERT INTO balstru_rule (balstru_id, account_id, pos_type, balance_side, target_balacc_id) VALUES
    ('IFRS_BS_PNL',  'ACC_BANK_CASH', NULL,                 'ANY', '1010'),
    ('IFRS_BS_PNL',  'ACC_SUSPENSE',  NULL,                 'ANY', '2020'),
    ('IFRS_BS_PNL',  'ACC_FEE_INC',   NULL,                 'ANY', '4010'),
    ('IFRS_BS_PNL',  'ACC_FEE_SEC',   NULL,                 'ANY', '4020'),
    ('IFRS_BS_PNL',  NULL,            'CUSTODY_SECURITIES', 'ANY', '9010'),
    ('IFRS_BS_PNL',  NULL,            'CLIENT_SECURITIES',  'ANY', '9020'),
    ('LGAAP_BS_PNL', 'ACC_BANK_CASH', NULL,                 'ANY', 'A100'),
    ('LGAAP_BS_PNL', 'ACC_FEE_INC',   NULL,                 'ANY', 'P100'),
    ('LGAAP_BS_PNL', 'ACC_FEE_SEC',   NULL,                 'ANY', 'P200'),
    ('LGAAP_BS_PNL', NULL,            'CUSTODY_SECURITIES', 'ANY', 'O100'),
    ('LGAAP_BS_PNL', NULL,            'CLIENT_SECURITIES',  'ANY', 'O200');
