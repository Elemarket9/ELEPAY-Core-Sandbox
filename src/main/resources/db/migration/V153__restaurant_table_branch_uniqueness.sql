-- A table number identifies a table within a merchant's branch, not across its chain.
-- The effective branch matches the application read paths, including legacy waiter assignments.
-- NULLS NOT DISTINCT preserves unique names for legacy tables without a branch.
CREATE UNIQUE INDEX uq_restaurant_table_number_branch
    ON restaurant_table (merchant_id, (COALESCE(branch_id, waiter_branch_id)), table_number)
    NULLS NOT DISTINCT;

ALTER TABLE restaurant_table DROP CONSTRAINT uq_restaurant_table;
