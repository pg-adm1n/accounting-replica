INSERT INTO balacc VALUES
 ('IFRS_BS_PNL','4020','4000','汇兑损益','LEAF','PNL'),
 ('LGAAP_BS_PNL','P200','P000','汇兑损益','LEAF','PNL');
INSERT INTO balstru_rule(balstru_id,pos_type,balance_side,target_balacc_id,container_id) VALUES
 ('IFRS_BS_PNL','FX_PNL','ANY','4020','LC/ACC_FX_PNL'),
 ('LGAAP_BS_PNL','FX_PNL','ANY','P200','LC/ACC_FX_PNL');
