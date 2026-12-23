-- Route approval binds the installed protocol and contract, not merely a mutable adapter name.
ALTER TABLE payment_route ADD COLUMN main_contract varchar(80), ADD COLUMN backup_contract varchar(80);
ALTER TABLE payment_route_history ADD COLUMN main_contract varchar(80), ADD COLUMN backup_contract varchar(80);
ALTER TABLE payment_route ADD CONSTRAINT payment_route_contract_format
    CHECK ((main_contract IS NULL OR main_contract ~ '^ISO_(8583|20022):[0-9a-f]{64}$')
        AND (backup_contract IS NULL OR (backup_rail IS NOT NULL AND backup_contract ~ '^ISO_(8583|20022):[0-9a-f]{64}$')));
ALTER TABLE rail_transaction ADD COLUMN bank_contract varchar(80);
ALTER TABLE rail_transaction ADD CONSTRAINT rail_tx_bank_contract_format
    CHECK (bank_contract IS NULL OR bank_contract ~ '^ISO_(8583|20022):[0-9a-f]{64}$');

-- Already transmitted ISO 8583 transactions retain the exact V138 binding.
UPDATE rail_transaction t SET bank_contract='ISO_8583:'||c.route_mac
FROM iso8583_edge_credit c
WHERE t.reference=c.canonical_ref AND t.rail=c.rail_id AND t.direction='payout';

CREATE FUNCTION rail_transaction_bank_pin_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.bank_contract IS DISTINCT FROM OLD.bank_contract OR
        (OLD.bank_contract IS NOT NULL AND NEW.rail IS DISTINCT FROM OLD.rail) THEN
        RAISE EXCEPTION 'Rail protocol and route are immutable after intent creation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER rail_transaction_bank_pin_guard BEFORE UPDATE ON rail_transaction
    FOR EACH ROW EXECUTE FUNCTION rail_transaction_bank_pin_guard();
