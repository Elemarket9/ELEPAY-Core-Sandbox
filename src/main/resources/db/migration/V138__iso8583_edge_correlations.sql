-- Operational correlation only, not a second ledger. Retain the original canonical reference forever
-- (subject to approved archive policy) so a restarted adapter cannot blindly resubmit a credit.
CREATE SEQUENCE iso8583_edge_trace_seq AS bigint MINVALUE 1 NO CYCLE;
CREATE TABLE iso8583_edge_credit (
    canonical_ref varchar(128) PRIMARY KEY,
    rail_id varchar(40) NOT NULL,
    rrn varchar(12) NOT NULL UNIQUE CHECK (rrn ~ '^[A-Z0-9]{12}$'),
    stan varchar(6) NOT NULL CHECK (stan ~ '^[0-9]{6}$'),
    route_mac varchar(64) NOT NULL CHECK (route_mac ~ '^[0-9a-f]{64}$'),
    request_mac varchar(64) NOT NULL CHECK (request_mac ~ '^[0-9a-f]{64}$'),
    destination_mac varchar(64) NOT NULL CHECK (destination_mac ~ '^[0-9a-f]{64}$'),
    amount bigint NOT NULL CHECK (amount > 0),
    currency varchar(3) NOT NULL CHECK (currency = 'GHS'),
    status varchar(8) NOT NULL DEFAULT 'UNKNOWN' CHECK (status IN ('UNKNOWN','PDNG','ACSC','RJCT')),
    local_rejected boolean NOT NULL DEFAULT false,
    CHECK (NOT local_rejected OR status = 'RJCT'),
    CHECK (local_rejected OR amount <= 999999999999),
    query_started boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX iso8583_edge_pending_idx ON iso8583_edge_credit(rail_id, updated_at)
    WHERE status IN ('UNKNOWN','PDNG');

-- Immutable request identity and monotonic terminal outcomes, even for ordinary application SQL.
CREATE FUNCTION iso8583_edge_credit_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.canonical_ref, NEW.rail_id, NEW.rrn, NEW.stan, NEW.route_mac, NEW.request_mac, NEW.destination_mac,
        NEW.amount, NEW.currency, NEW.local_rejected, NEW.created_at)
       IS DISTINCT FROM
       (OLD.canonical_ref, OLD.rail_id, OLD.rrn, OLD.stan, OLD.route_mac, OLD.request_mac, OLD.destination_mac,
        OLD.amount, OLD.currency, OLD.local_rejected, OLD.created_at)
       OR (OLD.query_started AND NOT NEW.query_started)
       OR (OLD.status IN ('ACSC','RJCT') AND NEW.status <> OLD.status)
    THEN RAISE EXCEPTION 'Immutable ISO edge correlation or terminal outcome'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER iso8583_edge_credit_guard BEFORE UPDATE ON iso8583_edge_credit
    FOR EACH ROW EXECUTE FUNCTION iso8583_edge_credit_guard();
