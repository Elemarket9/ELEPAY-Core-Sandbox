-- Ghana Card numbers submitted as a sole proprietor's TIN must not be persisted in plaintext.
-- Only new/re-entered personal TINs can receive a keyed hash, as the HMAC secret is never in PostgreSQL.
ALTER TABLE merchant_kyb_profile ADD COLUMN personal_tin_hash text;
UPDATE merchant_kyb_profile
SET tin = 'GHA-********' || right(tin, 3)
WHERE tin ~ '^GHA-[0-9]{9}-[0-9]$';
ALTER TABLE merchant_kyb_profile
    ADD CONSTRAINT merchant_kyb_no_plaintext_ghana_card_tin CHECK (tin IS NULL OR tin !~ '^GHA-[0-9]{9}-[0-9]$');
