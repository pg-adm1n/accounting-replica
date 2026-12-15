-- BALSTRU: a GL structure reads one PKO on one balance basis.
CREATE TABLE balstru (
    balstru_id    TEXT PRIMARY KEY,
    name          TEXT NOT NULL,
    pko_code      TEXT NOT NULL,
    balance_basis TEXT NOT NULL CHECK (balance_basis IN ('CONTRACTUAL', 'ACTUAL'))
);

-- BALACC: chart of accounts per structure; codes are independent between structures.
CREATE TABLE balacc (
    balstru_id TEXT NOT NULL REFERENCES balstru (balstru_id),
    balacc_id  TEXT NOT NULL,
    parent_id  TEXT,
    name       TEXT NOT NULL,
    node_type  TEXT NOT NULL CHECK (node_type IN ('OWNER', 'LEAF')),
    category   TEXT NOT NULL CHECK (category IN ('ASSET', 'LIABILITY', 'PNL')),
    PRIMARY KEY (balstru_id, balacc_id),
    FOREIGN KEY (balstru_id, parent_id) REFERENCES balacc (balstru_id, balacc_id)
);

-- BALSTRU_RULE: maps a position type to a leaf; balance_side drives the deposit <-> overdraft reclass.
CREATE TABLE balstru_rule (
    rule_id          INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    balstru_id       TEXT NOT NULL,
    pos_type         TEXT NOT NULL,
    balance_side     TEXT NOT NULL CHECK (balance_side IN ('ANY', 'DEBIT', 'CREDIT')),
    target_balacc_id TEXT NOT NULL,
    FOREIGN KEY (balstru_id, target_balacc_id) REFERENCES balacc (balstru_id, balacc_id)
);
