-- Exchange-traded contracts the bank holds against the clearing house (accounting pos_type CLEARING_CONTRACTS),
-- off balance in contract counts. Clients' contracts stay with their custody securities (9020 / O200).
INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category, cred_deb) VALUES
    ('IFRS_BS_PNL',  '9030', '9000', '清算所合约', 'LEAF', 'OFF_BALANCE', 'D'),
    ('LGAAP_BS_PNL', 'O300', 'O000', '清算所合约', 'LEAF', 'OFF_BALANCE', 'D');

INSERT INTO balstru_rule (balstru_id, account_id, pos_type, balance_side, target_balacc_id) VALUES
    ('IFRS_BS_PNL',  NULL, 'CLEARING_CONTRACTS', 'ANY', '9030'),
    ('LGAAP_BS_PNL', NULL, 'CLEARING_CONTRACTS', 'ANY', 'O300');
