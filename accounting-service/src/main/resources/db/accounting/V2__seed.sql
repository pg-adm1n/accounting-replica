INSERT INTO position (pos_id, account_id, pko_code, pos_type) VALUES
    ('POS_IFRS_BANK',   'ACC_BANK_CASH', 'IFRS_PKO',       'BANK_CASH'),
    ('POS_IFRS_SUSP',   'ACC_SUSPENSE',  'IFRS_PKO',       'SETTLEMENT_SUSPENSE'),
    ('POS_IFRS_FEE',    'ACC_FEE_INC',   'IFRS_PKO',       'FEE_INCOME'),
    ('POS_IFRS_CLI_A',  'ACC_CLIENT_A',  'IFRS_PKO',       'CLIENT_CASH'),
    ('POS_IFRS_CLI_B',  'ACC_CLIENT_B',  'IFRS_PKO',       'CLIENT_CASH'),
    -- Local GAAP books on settlement date in one step, so it has no suspense position.
    ('POS_LGAAP_BANK',  'ACC_BANK_CASH', 'LOCAL_GAAP_PKO', 'BANK_CASH'),
    ('POS_LGAAP_FEE',   'ACC_FEE_INC',   'LOCAL_GAAP_PKO', 'FEE_INCOME'),
    ('POS_LGAAP_CLI_A', 'ACC_CLIENT_A',  'LOCAL_GAAP_PKO', 'CLIENT_CASH'),
    ('POS_LGAAP_CLI_B', 'ACC_CLIENT_B',  'LOCAL_GAAP_PKO', 'CLIENT_CASH');

INSERT INTO system_account (role, account_id) VALUES
    ('BANK_CASH',           'ACC_BANK_CASH'),
    ('SETTLEMENT_SUSPENSE', 'ACC_SUSPENSE'),
    ('FEE_INCOME',          'ACC_FEE_INC');

INSERT INTO pko_routing (biz_type, event_status, pko_code) VALUES
    ('DEPOSIT',  'BOOKED',      'IFRS_PKO'),
    ('DEPOSIT',  'BOOKED',      'LOCAL_GAAP_PKO'),
    ('WIRE_OUT', 'TEMP_BOOKED', 'IFRS_PKO'),        -- trade date: IFRS only
    ('WIRE_OUT', 'BOOKED',      'IFRS_PKO'),        -- settlement date: both
    ('WIRE_OUT', 'BOOKED',      'LOCAL_GAAP_PKO');

INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual) VALUES
    -- DEPOSIT: same in both PKOs, both bases at once
    ('IFRS_PKO',       'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'BANK_CASH',           'DR', TRUE,  TRUE),
    ('IFRS_PKO',       'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'CR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'BANK_CASH',           'DR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'DEPOSIT',  'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'CR', TRUE,  TRUE),
    -- WIRE_OUT, IFRS, trade date: client against suspense, fee earned (contractual only)
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'PRINCIPAL', 'SETTLEMENT_SUSPENSE', 'CR', TRUE,  FALSE),
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'FEE',       'CLIENT_ACC',          'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'WIRE_OUT', 'TEMP_BOOKED', 'FEE',       'FEE_INCOME',          'CR', TRUE,  FALSE),
    -- WIRE_OUT, IFRS, settlement: clear suspense against cash (contractual); settle everything (actual)
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'SETTLEMENT_SUSPENSE', 'DR', TRUE,  FALSE),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'BANK_CASH',           'CR', TRUE,  TRUE),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', FALSE, TRUE),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', FALSE, TRUE),
    ('IFRS_PKO',       'WIRE_OUT', 'BOOKED',      'FEE',       'FEE_INCOME',          'CR', FALSE, TRUE),
    -- WIRE_OUT, Local GAAP, settlement: one step, no suspense
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'BANK_CASH',           'CR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'PRINCIPAL', 'CLIENT_ACC',          'DR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'FEE',       'CLIENT_ACC',          'DR', TRUE,  TRUE),
    ('LOCAL_GAAP_PKO', 'WIRE_OUT', 'BOOKED',      'FEE',       'FEE_INCOME',          'CR', TRUE,  TRUE);
