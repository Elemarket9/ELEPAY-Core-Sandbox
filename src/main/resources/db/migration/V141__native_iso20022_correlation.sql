CREATE TABLE iso20022_edge_credit (
    canonical_ref varchar(128) PRIMARY KEY,
    rail_id varchar(64) NOT NULL,
    bank_contract varchar(80) NOT NULL CHECK(bank_contract ~ '^ISO_20022:[0-9a-f]{64}$'),
    destination_mac varchar(64) NOT NULL CHECK(destination_mac ~ '^[0-9a-f]{64}$'),
    amount bigint NOT NULL CHECK(amount>0),
    currency varchar(3) NOT NULL CHECK(currency='GHS'),
    status varchar(8) NOT NULL DEFAULT 'UNKNOWN' CHECK(status IN ('UNKNOWN','PDNG','ACSC','RJCT')),
    local_rejected boolean NOT NULL DEFAULT false CHECK(NOT local_rejected OR status='RJCT'),
    query_started boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE FUNCTION native_iso_credit_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.canonical_ref,NEW.rail_id,NEW.bank_contract,NEW.destination_mac,NEW.amount,NEW.currency,NEW.local_rejected,NEW.created_at)
      IS DISTINCT FROM (OLD.canonical_ref,OLD.rail_id,OLD.bank_contract,OLD.destination_mac,OLD.amount,OLD.currency,OLD.local_rejected,OLD.created_at)
      OR (OLD.query_started AND NOT NEW.query_started)
      OR (OLD.status IN ('ACSC','RJCT') AND NEW.status<>OLD.status)
    THEN RAISE EXCEPTION 'Native ISO correlation is immutable or terminal'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER native_iso_credit_guard BEFORE UPDATE ON iso20022_edge_credit
    FOR EACH ROW EXECUTE FUNCTION native_iso_credit_guard();
CREATE TRIGGER native_iso_credit_no_delete BEFORE DELETE OR TRUNCATE ON iso20022_edge_credit
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
