-- Conflicting late success must block retries without asserting that the full payment was made.
-- Keep it separate from late_success_at, which is the once-only bookkeeping marker.
ALTER TABLE rail_transaction ADD COLUMN late_success_review_at timestamptz;
CREATE INDEX rail_transaction_late_success_review ON rail_transaction (created_at)
    WHERE status = 'failed' AND late_success_review_at IS NOT NULL AND late_success_at IS NULL;
