-- 1. 总账结构表 (BALSTRU)：绑定 PKO 与余额读取口径
CREATE TABLE balstru (
    balstru_id     TEXT PRIMARY KEY,          -- IFRS_BS_PNL | LGAAP_BS_PNL
    name           TEXT NOT NULL,
    pko_code       TEXT NOT NULL,             -- IFRS_PKO | LOCAL_GAAP_PKO
    balance_basis  TEXT NOT NULL              -- CONTRACTUAL | ACTUAL
);

-- 2. 总账科目表 (BALACC_LD)：复合主键，允许不同准则使用完全独立的科目编码
CREATE TABLE balacc (
    balstru_id     TEXT NOT NULL,
    balacc_id      TEXT NOT NULL,
    parent_id      TEXT,
    name           TEXT NOT NULL,
    node_type      TEXT NOT NULL,             -- OWNER | LEAF
    category       TEXT NOT NULL,             -- ASSET | LIABILITY | PNL
    PRIMARY KEY (balstru_id, balacc_id),
    FOREIGN KEY (balstru_id) REFERENCES balstru(balstru_id),
    FOREIGN KEY (balstru_id, parent_id) REFERENCES balacc(balstru_id, balacc_id)
);

-- 3. 平衡映射规则表 (BALSTRU_RULE_LD)：只读头寸并按正负动态重分类
CREATE TABLE balstru_rule (
    rule_id           INTEGER PRIMARY KEY AUTOINCREMENT,
    balstru_id        TEXT NOT NULL,
    pos_type          TEXT NOT NULL,          -- BANK_CASH | CLIENT_CASH | SETTLEMENT_SUSPENSE | FEE_INCOME
    balance_cond      TEXT NOT NULL,          -- ALL | POSITIVE | NEGATIVE
    target_balacc_id  TEXT NOT NULL,
    use_abs           INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (balstru_id, target_balacc_id) REFERENCES balacc(balstru_id, balacc_id)
);
