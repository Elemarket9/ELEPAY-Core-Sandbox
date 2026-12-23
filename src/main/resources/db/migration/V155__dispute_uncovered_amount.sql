-- A chargeback is recorded even when the merchant has already withdrawn the money. The part the merchant's
-- balance could not cover is booked to the merchant's chargeback-debt account and recorded here.
ALTER TABLE dispute ADD COLUMN uncovered_amount bigint NOT NULL DEFAULT 0;
ALTER TABLE dispute ADD CONSTRAINT dispute_uncovered_amount_valid CHECK (uncovered_amount >= 0 AND uncovered_amount <= amount);

-- The merchant's chargeback-debt account: negative while the merchant owes.
ALTER TABLE ledger_account DROP CONSTRAINT IF EXISTS ledger_account_bucket_check;
ALTER TABLE ledger_account ADD CONSTRAINT ledger_account_bucket_check CHECK (bucket IN (
    'available', 'pending', 'reserved', 'clearing', 'revenue', 'suspense', 'refunds_in_flight', 'disputes',
    'rail_fees', 'fx_clearing', 'fx_in_flight', 'deferred_revenue', 'revenue_earned',
    'operating', 'holding', 'rewards', 'cross_cell_in_transit', 'chargeback_debt'
));
