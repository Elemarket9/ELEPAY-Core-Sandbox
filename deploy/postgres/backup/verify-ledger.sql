-- Proves a restored ELEPAY database is a sound ledger and that the business records agree with it. Run against the RESTORED copy, never production.
-- Fails (non-zero exit with ON_ERROR_STOP) if any check fails; prints a short report otherwise.
\set ON_ERROR_STOP on
\pset footer off
SELECT 'transactions' AS item, count(*)::text AS value FROM journal_transaction
UNION ALL SELECT 'journal entries', count(*)::text FROM journal_entry
UNION ALL SELECT 'ledger accounts', count(*)::text FROM ledger_account
UNION ALL SELECT 'audit log rows', count(*)::text FROM audit_log
UNION ALL SELECT 'latest posting', COALESCE(max(posted_at)::text, 'none') FROM journal_transaction
UNION ALL SELECT 'migrations', COALESCE(max(version::int)::text, 'none') FROM flyway_schema_history WHERE success;

DO $$
DECLARE
    unbalanced bigint;
    drifted bigint;
    failed_migrations bigint;
BEGIN
    -- 1. Double entry: every transaction nets to zero in each currency.
    SELECT count(*) INTO unbalanced FROM (
        SELECT transaction_id, currency FROM journal_entry GROUP BY 1, 2 HAVING sum(amount) <> 0) t;
    -- 2. Every stored balance equals the sum of its journal entries.
    SELECT count(*) INTO drifted FROM ledger_account_reconstruction WHERE projected_balance <> journal_balance;
    -- 3. The schema is complete: no failed migration.
    SELECT count(*) INTO failed_migrations FROM flyway_schema_history WHERE NOT success;
    IF unbalanced > 0 THEN RAISE EXCEPTION 'LEDGER CHECK FAILED: % unbalanced transaction(s)', unbalanced; END IF;
    IF drifted > 0 THEN RAISE EXCEPTION 'LEDGER CHECK FAILED: % account balance(s) differ from the journal', drifted; END IF;
    IF failed_migrations > 0 THEN RAISE EXCEPTION 'SCHEMA CHECK FAILED: % failed migration(s)', failed_migrations; END IF;
    RAISE NOTICE 'LEDGER OK: every transaction balances and every balance matches its journal';
END $$;

-- Business records agree with the ledger. Each check counts violations; all are reported before failing.
DO $$
DECLARE
    failures text[] := ARRAY[]::text[];
    n bigint;
BEGIN
    -- 4. No account is below zero unless it is allowed to be (customer and merchant balances never are).
    SELECT count(*) INTO n FROM ledger_account WHERE NOT allow_negative AND balance < 0;
    IF n > 0 THEN failures := failures || format('%s account(s) below zero that may not go negative', n); END IF;

    -- 5. A paid checkout has its payment posting, and the customer paid the subtotal plus the customer fee.
    SELECT count(*) INTO n FROM checkout WHERE status = 'paid'
        AND (journal_tx IS NULL OR total_paid IS DISTINCT FROM subtotal + customer_fee);
    IF n > 0 THEN failures := failures || format('%s paid checkout(s) without a posting or with a wrong total', n); END IF;

    -- 6. A paid checkout's lines add up to its subtotal.
    SELECT count(*) INTO n FROM (
        SELECT c.id FROM checkout c JOIN checkout_allocation a ON a.checkout_id = c.id
        WHERE c.status = 'paid' GROUP BY c.id, c.subtotal HAVING sum(a.amount) <> c.subtotal) t;
    IF n > 0 THEN failures := failures || format('%s paid checkout(s) whose lines do not add up to the subtotal', n); END IF;

    -- 7. No line is refunded, disputed, settled or released beyond what it holds.
    SELECT count(*) INTO n FROM checkout_allocation
    WHERE least(refunded, disputed, pending_amount, settled_amount, reserve_released) < 0
       OR refunded + disputed > amount OR settled_amount > amount
       OR reserve_released > reserve_amount OR refunded_fee > merchant_fee;
    IF n > 0 THEN failures := failures || format('%s checkout line(s) refunded, disputed or settled beyond their amount', n); END IF;

    -- 8. A line's refunded total matches its refund records. A failed rail refund still counts: the merchant
    --    has paid it and the money waits in refunds_in_flight to be retried or credited to the customer.
    SELECT count(*) INTO n FROM (
        SELECT a.checkout_id FROM checkout_allocation a
        LEFT JOIN refund r ON r.checkout_id = a.checkout_id AND r.line = a.line
        GROUP BY a.checkout_id, a.line, a.refunded HAVING a.refunded <> coalesce(sum(r.amount), 0)) t;
    IF n > 0 THEN failures := failures || format('%s checkout line(s) whose refunded total differs from its refunds', n); END IF;

    -- 9. A payout that left was reserved first and has its completion posting.
    SELECT count(*) INTO n FROM payout
    WHERE amount <= 0 OR (status <> 'rejected' AND reservation_tx IS NULL)
       OR (status = 'succeeded' AND completion_tx IS NULL);
    IF n > 0 THEN failures := failures || format('%s payout(s) missing a reservation or completion posting', n); END IF;

    -- 10. Every dispute held the money, and every decided dispute posted its outcome.
    SELECT count(*) INTO n FROM dispute
    WHERE hold_tx IS NULL OR (status <> 'open') <> (resolution_tx IS NOT NULL);
    IF n > 0 THEN failures := failures || format('%s dispute(s) without a hold or with a mismatched resolution', n); END IF;

    IF cardinality(failures) > 0 THEN
        RAISE EXCEPTION 'RECORDS CHECK FAILED: %', array_to_string(failures, '; ');
    END IF;
    RAISE NOTICE 'RECORDS OK: checkouts, refunds, payouts and disputes agree with the ledger';
END $$;
