-- Recall cases never touch the ledger. Funds return only against authenticated, final settlement evidence.
ALTER TABLE rail_transaction ADD COLUMN bank_returned_amount bigint NOT NULL DEFAULT 0
    CHECK (bank_returned_amount>=0 AND bank_returned_amount<=amount);
ALTER TABLE payout ADD COLUMN bank_returned_amount bigint NOT NULL DEFAULT 0
    CHECK (bank_returned_amount>=0 AND bank_returned_amount<=amount);

CREATE TABLE bank_recall_case (
    case_id varchar(35) PRIMARY KEY,
    rail_tx_id uuid NOT NULL REFERENCES rail_transaction(id),
    bank_contract varchar(80) NOT NULL,
    reason varchar(4) NOT NULL CHECK (reason IN ('DUPL','FRAD','TECH','CUST','AM09','FOCR')),
    narrative varchar(140),
    requested_by varchar(128) NOT NULL,
    status varchar(20) NOT NULL DEFAULT 'REQUESTED' CHECK(status IN ('REQUESTED','SENT','ACCEPTED','REJECTED','EXPIRED')),
    resolution_hash varchar(64) CHECK(resolution_hash IS NULL OR resolution_hash ~ '^[0-9a-f]{64}$'),
    dispatch_by varchar(128),
    requested_amount bigint CHECK(requested_amount>0),
    CHECK (status='REQUESTED' OR status='EXPIRED' OR (dispatch_by IS NOT NULL AND dispatch_by<>requested_by AND requested_amount IS NOT NULL)),
    CHECK (status NOT IN ('ACCEPTED','REJECTED') OR (resolution_hash IS NOT NULL AND resolved_at IS NOT NULL)),
    created_at timestamptz NOT NULL DEFAULT now(),
    resolved_at timestamptz
);
CREATE FUNCTION bank_recall_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.case_id,NEW.rail_tx_id,NEW.bank_contract,NEW.reason,NEW.narrative,NEW.requested_by,NEW.created_at)
       IS DISTINCT FROM (OLD.case_id,OLD.rail_tx_id,OLD.bank_contract,OLD.reason,OLD.narrative,OLD.requested_by,OLD.created_at)
       OR NOT ((OLD.status='REQUESTED' AND NEW.status IN ('SENT','EXPIRED')) OR
               (OLD.status='SENT' AND NEW.status IN ('ACCEPTED','REJECTED')))
       OR (OLD.status='SENT' AND (NEW.dispatch_by,NEW.requested_amount) IS DISTINCT FROM (OLD.dispatch_by,OLD.requested_amount))
    THEN RAISE EXCEPTION 'Illegal recall state transition'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER bank_recall_guard BEFORE UPDATE ON bank_recall_case FOR EACH ROW EXECUTE FUNCTION bank_recall_guard();
CREATE TRIGGER bank_recall_no_delete BEFORE DELETE OR TRUNCATE ON bank_recall_case
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

CREATE UNIQUE INDEX bank_recall_open_idx ON bank_recall_case(rail_tx_id)
    WHERE status IN ('REQUESTED','SENT','ACCEPTED');

CREATE TABLE bank_return_receipt (
    rail_id varchar(64) NOT NULL,
    return_id varchar(35) NOT NULL,
    rail_tx_id uuid NOT NULL REFERENCES rail_transaction(id),
    original_reference varchar(128) NOT NULL,
    original_network_ref varchar(128) NOT NULL,
    bank_contract varchar(80) NOT NULL,
    amount bigint NOT NULL CHECK(amount>0),
    currency varchar(3) NOT NULL CHECK(currency='GHS'),
    reason varchar(4) NOT NULL CHECK(reason IN ('AC01','AC04','AC06','AM04','DUPL','FRAD','TECH','CUST','FOCR')),
    raw_hash varchar(64) NOT NULL UNIQUE CHECK(raw_hash ~ '^[0-9a-f]{64}$'),
    case_id varchar(35) REFERENCES bank_recall_case(case_id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(rail_id,return_id)
);
CREATE INDEX bank_return_receipt_original ON bank_return_receipt(rail_tx_id);

-- Every accepted receipt increments an original row exactly once. A failed cap or binding rolls
-- back the receipt itself, including on concurrent inserts. The ledger posts in the same transaction.
CREATE FUNCTION bank_return_apply_cap() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.case_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM bank_recall_case c WHERE c.case_id=NEW.case_id AND c.rail_tx_id=NEW.rail_tx_id
        AND c.bank_contract=NEW.bank_contract AND c.status IN ('SENT','ACCEPTED')
    ) THEN RAISE EXCEPTION 'Return recall binding invalid'; END IF;
    UPDATE rail_transaction
    SET bank_returned_amount=bank_returned_amount+NEW.amount,
        status=CASE WHEN bank_returned_amount+NEW.amount=amount THEN 'returned' ELSE status END,
        updated_at=now()
    WHERE id=NEW.rail_tx_id AND rail=NEW.rail_id AND bank_contract=NEW.bank_contract
      AND reference=NEW.original_reference AND rail_reference=NEW.original_network_ref
      AND currency=NEW.currency AND direction='payout' AND purpose='payout'
      AND status='succeeded' AND NEW.amount<=amount-bank_returned_amount;
    IF NOT FOUND THEN RAISE EXCEPTION 'Return exceeds available settled amount or original binding invalid'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER bank_return_apply_cap AFTER INSERT ON bank_return_receipt
    FOR EACH ROW EXECUTE FUNCTION bank_return_apply_cap();
CREATE TRIGGER bank_return_receipt_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON bank_return_receipt
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

-- A return counter cannot be independently changed to permit a larger second return.
CREATE FUNCTION bank_return_counter_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.bank_returned_amount IS DISTINCT FROM OLD.bank_returned_amount AND
       (NEW.bank_returned_amount<OLD.bank_returned_amount OR NEW.bank_returned_amount <>
        (SELECT COALESCE(SUM(amount),0) FROM bank_return_receipt WHERE rail_tx_id=NEW.id)) THEN
        RAISE EXCEPTION 'Bank return counter must equal immutable receipt total';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER bank_return_counter_guard BEFORE UPDATE ON rail_transaction
    FOR EACH ROW EXECUTE FUNCTION bank_return_counter_guard();

-- The SAF queue is a review/reconciliation intent, NOT authorization to reverse an ambiguous credit.
-- No default wire worker or guessed DE56 contract is enabled.
CREATE TABLE bank_technical_reversal (
    rail_tx_id uuid PRIMARY KEY REFERENCES rail_transaction(id),
    bank_contract varchar(80) NOT NULL,
    original_reference varchar(128) NOT NULL,
    original_rrn varchar(12) NOT NULL,
    amount bigint NOT NULL CHECK(amount>0),
    status varchar(20) NOT NULL DEFAULT 'REVIEW_REQUIRED'
        CHECK(status IN ('REVIEW_REQUIRED','READY','IN_FLIGHT','ACKNOWLEDGED','EXHAUSTED')),
    attempts integer NOT NULL DEFAULT 0 CHECK(attempts>=0),
    next_retry_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now()
);
