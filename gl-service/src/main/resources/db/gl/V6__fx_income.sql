INSERT INTO balacc(balstru_id,balacc_id,parent_id,name,node_type,category,cred_deb) VALUES
 ('IFRS_BS_PNL','4040','4000','汇兑损益','LEAF','PNL','C'),
 ('LGAAP_BS_PNL','P400','P000','汇兑损益','LEAF','PNL','C');
INSERT INTO balstru_rule(balstru_id,pos_type,balance_side,target_balacc_id,container_id) VALUES
 ('IFRS_BS_PNL','FX_PNL','ANY','4040','LC/ACC_FX_PNL'),
 ('LGAAP_BS_PNL','FX_PNL','ANY','P400','LC/ACC_FX_PNL');
