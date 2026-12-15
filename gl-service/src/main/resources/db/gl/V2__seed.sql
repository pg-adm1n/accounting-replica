INSERT INTO balstru (balstru_id, name, pko_code, balance_basis) VALUES
    ('IFRS_BS_PNL',  'IFRS (trade date)',            'IFRS_PKO',       'CONTRACTUAL'),
    ('LGAAP_BS_PNL', 'Local GAAP (settlement date)', 'LOCAL_GAAP_PKO', 'ACTUAL');

INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category) VALUES
    ('IFRS_BS_PNL',  '1000', NULL,   '资产总计',          'OWNER', 'ASSET'),
    ('IFRS_BS_PNL',  '1010', '1000', '存放同业现金',      'LEAF',  'ASSET'),
    ('IFRS_BS_PNL',  '1020', '1000', '客户透支 (重分类)', 'LEAF',  'ASSET'),
    ('IFRS_BS_PNL',  '2000', NULL,   '负债总计',          'OWNER', 'LIABILITY'),
    ('IFRS_BS_PNL',  '2010', '2000', '客户活期存款',      'LEAF',  'LIABILITY'),
    ('IFRS_BS_PNL',  '2020', '2000', '在途交割过渡款',    'LEAF',  'LIABILITY'),
    ('IFRS_BS_PNL',  '4000', NULL,   '损益总计',          'OWNER', 'PNL'),
    ('IFRS_BS_PNL',  '4010', '4000', '手续费收入',        'LEAF',  'PNL'),
    ('LGAAP_BS_PNL', 'A000', NULL,   '资产合计',          'OWNER', 'ASSET'),
    ('LGAAP_BS_PNL', 'A100', 'A000', '银行现金',          'LEAF',  'ASSET'),
    ('LGAAP_BS_PNL', 'A200', 'A000', '客户垫款/透支',     'LEAF',  'ASSET'),
    ('LGAAP_BS_PNL', 'L000', NULL,   '负债合计',          'OWNER', 'LIABILITY'),
    ('LGAAP_BS_PNL', 'L100', 'L000', '吸收客户存款',      'LEAF',  'LIABILITY'),
    ('LGAAP_BS_PNL', 'P000', NULL,   '当期损益',          'OWNER', 'PNL'),
    ('LGAAP_BS_PNL', 'P100', 'P000', '中间业务费收入',    'LEAF',  'PNL');

INSERT INTO balstru_rule (balstru_id, pos_type, balance_side, target_balacc_id) VALUES
    ('IFRS_BS_PNL',  'BANK_CASH',           'ANY',    '1010'),
    ('IFRS_BS_PNL',  'CLIENT_CASH',         'CREDIT', '2010'),
    ('IFRS_BS_PNL',  'CLIENT_CASH',         'DEBIT',  '1020'),
    ('IFRS_BS_PNL',  'SETTLEMENT_SUSPENSE', 'ANY',    '2020'),
    ('IFRS_BS_PNL',  'FEE_INCOME',          'ANY',    '4010'),
    ('LGAAP_BS_PNL', 'BANK_CASH',           'ANY',    'A100'),
    ('LGAAP_BS_PNL', 'CLIENT_CASH',         'CREDIT', 'L100'),
    ('LGAAP_BS_PNL', 'CLIENT_CASH',         'DEBIT',  'A200'),
    ('LGAAP_BS_PNL', 'FEE_INCOME',          'ANY',    'P100');
