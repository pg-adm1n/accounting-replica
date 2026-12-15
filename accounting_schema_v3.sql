-- 1. 底层头寸表：同一逻辑账户 (account_id) 在不同 PKO 下拥有独立头寸与独立乐观锁版本
CREATE TABLE positions (
    pos_id               TEXT PRIMARY KEY,
    account_id           TEXT NOT NULL,                -- 逻辑账户，如 ACC_CLIENT_B / ACC_BANK_CASH
    pko_code             TEXT NOT NULL,                -- IFRS_PKO | LOCAL_GAAP_PKO
    pos_type             TEXT NOT NULL,                -- BANK_CASH | CLIENT_CASH | SETTLEMENT_SUSPENSE | FEE_INCOME
    currency             TEXT NOT NULL DEFAULT 'USD',
    contractual_balance  TEXT NOT NULL DEFAULT '0.00',
    actual_balance       TEXT NOT NULL DEFAULT '0.00',
    version              INTEGER NOT NULL DEFAULT 0,
    UNIQUE (account_id, pko_code)
);

-- 2. PKO 触发路由表：显式控制某业务事件需要触发哪些 PKO 平行记账
CREATE TABLE pko_routing (
    biz_type             TEXT NOT NULL,
    event_status         TEXT NOT NULL,
    pko_code             TEXT NOT NULL,
    PRIMARY KEY (biz_type, event_status, pko_code)
);

-- 3. 记账规则表：按 (pko_code, biz_type, event_status) 分别配置
CREATE TABLE booking_rules (
    rule_id              INTEGER PRIMARY KEY AUTOINCREMENT,
    pko_code             TEXT NOT NULL,
    biz_type             TEXT NOT NULL,
    event_status         TEXT NOT NULL,
    book_kind            TEXT NOT NULL,                -- PRINCIPAL | FEE
    target_role          TEXT NOT NULL,                -- CLIENT_ACC | BANK_CASH | SETTLEMENT_SUSPENSE | FEE_INCOME
    sign                 INTEGER NOT NULL,             -- +1 | -1
    affects_contractual  INTEGER NOT NULL,             -- 1 | 0
    affects_actual       INTEGER NOT NULL              -- 1 | 0
);

-- 4. 不可变分录流水表 (Append-Only)
CREATE TABLE booking_tx (
    tx_id                INTEGER PRIMARY KEY AUTOINCREMENT,
    ref_id               TEXT NOT NULL,
    pko_code             TEXT NOT NULL,
    pos_id               TEXT NOT NULL,
    book_kind            TEXT NOT NULL,
    event_status         TEXT NOT NULL,
    contractual_delta    TEXT NOT NULL DEFAULT '0.00',
    actual_delta         TEXT NOT NULL DEFAULT '0.00',
    is_storno            INTEGER NOT NULL DEFAULT 0,
    storno_ref_tx_id     INTEGER,
    created_at           TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (pos_id)           REFERENCES positions(pos_id),
    FOREIGN KEY (storno_ref_tx_id) REFERENCES booking_tx(tx_id)
);

CREATE INDEX idx_booking_tx_ref ON booking_tx (ref_id, pko_code, event_status);
