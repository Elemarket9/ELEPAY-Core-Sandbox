-- Single-SIM bound USSD withdrawal phone per merchant with cooling-off protection.
ALTER TABLE merchant
    ADD COLUMN IF NOT EXISTS ussd_withdrawal_phone text,
    ADD COLUMN IF NOT EXISTS ussd_withdrawal_phone_cooling_off_until timestamptz;

UPDATE merchant
SET ussd_withdrawal_phone = contact_phone
WHERE ussd_withdrawal_phone IS NULL;

ALTER TABLE merchant
    ALTER COLUMN ussd_withdrawal_phone SET NOT NULL;

CREATE INDEX IF NOT EXISTS merchant_ussd_withdrawal_phone_idx
    ON merchant (ussd_withdrawal_phone);

CREATE OR REPLACE FUNCTION merchant_default_ussd_withdrawal_phone()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.ussd_withdrawal_phone IS NULL THEN
        NEW.ussd_withdrawal_phone := NEW.contact_phone;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_merchant_default_ussd_withdrawal_phone ON merchant;
CREATE TRIGGER trg_merchant_default_ussd_withdrawal_phone
    BEFORE INSERT ON merchant
    FOR EACH ROW
    EXECUTE FUNCTION merchant_default_ussd_withdrawal_phone();
