-- A reader sale the provider confirmed as cancelled frees the bill for another tender.
ALTER TABLE pos_managed_card_sale DROP CONSTRAINT pos_managed_card_sale_state_check;
ALTER TABLE pos_managed_card_sale ADD CONSTRAINT pos_managed_card_sale_state_check
    CHECK (state IN ('WAITING', 'DECLINED', 'RECORDED', 'REVIEW', 'CANCELLED'));
