-- Enforce case-insensitive table number uniqueness within a merchant's branch.
-- Mirrors V153's effective branch expression (COALESCE(branch_id, waiter_branch_id))
-- and preserves uniqueness for legacy tables without a branch via NULLS NOT DISTINCT.
--
-- Before creating the unique index, deterministically rename any existing
-- case-insensitive duplicates (keeping the row with the smallest id untouched;
-- restaurant_table has no created_at column) within varchar(32) while guaranteeing
-- no collision with existing table numbers in the same merchant/branch.
DO $$
DECLARE
    dup RECORD;
    suffix TEXT;
    candidate TEXT;
    attempt INT;
BEGIN
    FOR dup IN
        SELECT id, merchant_id, eff_branch, table_number
        FROM (
            SELECT id,
                   merchant_id,
                   COALESCE(branch_id, waiter_branch_id) AS eff_branch,
                   table_number,
                   ROW_NUMBER() OVER (
                       PARTITION BY merchant_id, COALESCE(branch_id, waiter_branch_id), lower(table_number)
                       ORDER BY id ASC
                   ) AS rn
            FROM restaurant_table
        ) ranked
        WHERE rn > 1
        ORDER BY id ASC
    LOOP
        attempt := 0;
        LOOP
            IF attempt = 0 THEN
                suffix := '-dup-' || substr(replace(dup.id::text, '-', ''), 1, 6);
            ELSE
                suffix := '-dup-' || substr(replace(dup.id::text, '-', ''), 1, 4) || '-' || attempt::text;
            END IF;
            candidate := left(dup.table_number, 32 - length(suffix)) || suffix;

            EXIT WHEN NOT EXISTS (
                SELECT 1
                FROM restaurant_table t
                WHERE t.merchant_id = dup.merchant_id
                  AND COALESCE(t.branch_id, t.waiter_branch_id) IS NOT DISTINCT FROM dup.eff_branch
                  AND lower(t.table_number) = lower(candidate)
            );
            attempt := attempt + 1;
        END LOOP;

        UPDATE restaurant_table
        SET table_number = candidate
        WHERE id = dup.id;
    END LOOP;
END $$;

DROP INDEX IF EXISTS uq_restaurant_table_number_branch;

CREATE UNIQUE INDEX uq_restaurant_table_number_branch
    ON restaurant_table (merchant_id, (COALESCE(branch_id, waiter_branch_id)), lower(table_number))
    NULLS NOT DISTINCT;
