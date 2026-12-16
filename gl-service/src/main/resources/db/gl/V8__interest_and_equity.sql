ALTER TABLE balacc DROP CONSTRAINT balacc_category_check;
ALTER TABLE balacc ADD CONSTRAINT balacc_category_check CHECK(category IN ('ASSET','LIABILITY','PNL','EQUITY','OFF_BALANCE'));
INSERT INTO balacc(balstru_id,balacc_id,parent_id,name,node_type,category,cred_deb) VALUES
 ('IFRS_BS_PNL','4030','4000','存款利息支出','LEAF','PNL','D'),
 ('LGAAP_BS_PNL','P300','P000','存款利息支出','LEAF','PNL','D'),
 ('IFRS_BS_PNL','3000',NULL,'权益','OWNER','EQUITY','C'),
 ('LGAAP_BS_PNL','E000',NULL,'权益','OWNER','EQUITY','C'),
 ('IFRS_BS_PNL','3010','3000','留存收益','LEAF','EQUITY','C'),
 ('LGAAP_BS_PNL','E100','E000','留存收益','LEAF','EQUITY','C');
INSERT INTO balstru_rule(balstru_id,pos_type,balance_side,target_balacc_id,container_id) VALUES
 ('IFRS_BS_PNL','INTEREST_EXPENSE','ANY','4030','LC/ACC_INTEREST'),
 ('LGAAP_BS_PNL','INTEREST_EXPENSE','ANY','P300','LC/ACC_INTEREST'),
 ('IFRS_BS_PNL','RETAINED_EARNINGS','ANY','3010','LC/ACC_RETAINED'),
 ('LGAAP_BS_PNL','RETAINED_EARNINGS','ANY','E100','LC/ACC_RETAINED');
