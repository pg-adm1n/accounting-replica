INSERT INTO balacc (balstru_id,balacc_id,parent_id,name,node_type,category)
SELECT balstru_id,prefix||k,parent,label,'LEAF','LIABILITY'
FROM (VALUES ('IFRS_BS_PNL','2','2000'),('LGAAP_BS_PNL','L','L000')) a(balstru_id,prefix,parent)
CROSS JOIN (VALUES ('310','代收税款'),('320','外部费用应付'),('330','外汇清算')) b(k,label);
ALTER TABLE balstru_rule ADD COLUMN container_id text;
INSERT INTO balstru_rule(balstru_id,pos_type,balance_side,target_balacc_id,container_id)
SELECT balstru_id,role,'ANY',prefix||k,'LC/'||account
FROM (VALUES ('IFRS_BS_PNL','2'),('LGAAP_BS_PNL','L')) a(balstru_id,prefix)
CROSS JOIN (VALUES ('310','TAX_PAYABLE','ACC_TAX'),('320','EXTERNAL_PAYABLE','ACC_EXTERNAL'),
                   ('330','FX_CLEARING','ACC_FX')) b(k,role,account);
UPDATE balstru_rule SET container_id=CASE pos_type WHEN 'BANK_CASH' THEN 'LC/ACC_BANK_CASH'
    WHEN 'SETTLEMENT_SUSPENSE' THEN 'LC/ACC_SUSPENSE' WHEN 'FEE_INCOME' THEN 'LC/ACC_FEE_INC' END
WHERE container_id IS NULL;
