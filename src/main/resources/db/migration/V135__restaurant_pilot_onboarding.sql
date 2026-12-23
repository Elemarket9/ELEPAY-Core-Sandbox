ALTER TABLE merchant ADD COLUMN restaurant_pilot BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE merchant ADD CONSTRAINT restaurant_pilot_merchant_kind
    CHECK (NOT restaurant_pilot OR kind = 'merchant');
CREATE INDEX merchant_restaurant_pilot_queue_idx ON merchant (status, created_at DESC, id)
    WHERE restaurant_pilot;
ALTER TABLE merchant ADD COLUMN restaurant_pilot_first_shift_checked_at TIMESTAMPTZ;
ALTER TABLE merchant ADD CONSTRAINT restaurant_pilot_shift_requires_pilot
    CHECK (restaurant_pilot OR restaurant_pilot_first_shift_checked_at IS NULL);
