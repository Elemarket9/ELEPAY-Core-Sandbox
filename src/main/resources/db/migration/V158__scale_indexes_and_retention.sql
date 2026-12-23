-- National-scale indexes for retention cleanup, ops overview queries, and hot-path lookups.
CREATE INDEX IF NOT EXISTS callback_replay_nonce_seen_at_idx
    ON callback_replay_nonce (seen_at);

CREATE INDEX IF NOT EXISTS checkout_paid_at_idx
    ON checkout (paid_at)
    WHERE paid_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS webhook_delivery_dead_idx
    ON webhook_delivery (event_id)
    WHERE status = 'dead';

CREATE INDEX IF NOT EXISTS dispute_open_idx
    ON dispute (id)
    WHERE status = 'open';

CREATE INDEX IF NOT EXISTS outbox_event_published_at_idx
    ON outbox_event (published_at, sequence)
    WHERE status = 'PUBLISHED' AND published_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS ledger_account_positive_owner_idx
    ON ledger_account (owner_type, bucket, currency, id)
    WHERE balance > 0;

CREATE INDEX IF NOT EXISTS idempotent_request_expires_at_idx
    ON idempotent_request (expires_at);

CREATE INDEX IF NOT EXISTS ingestion_event_completed_at_idx
    ON ingestion_event (completed_at)
    WHERE status = 'COMPLETED';
