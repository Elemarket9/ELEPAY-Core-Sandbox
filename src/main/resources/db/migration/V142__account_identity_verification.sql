-- Identity checks for a person's sign-in account (e.g. a merchant's founding owner), keyed by sign-in subject.
-- Unlike ghana_card_verification (wallet customers, stores the name the person typed), this keeps the name the
-- national registry returned, which is what may be compared with a payment network's account holder name.
-- The card number itself is never stored: only a keyed hash (duplicate detection) and its last three digits.
CREATE TABLE account_identity_verification (
    id             uuid PRIMARY KEY,
    subject        text        NOT NULL CHECK (length(subject) BETWEEN 1 AND 320),
    document_type  varchar(16) NOT NULL CHECK (document_type = 'ghana_card'),
    document_hash  text        NOT NULL CHECK (length(document_hash) <= 200),
    document_last3 varchar(3)  NOT NULL CHECK (document_last3 ~ '^([0-9]{3}|\*\*\*)$'),
    status         varchar(16) NOT NULL CHECK (status IN ('VERIFIED', 'MISMATCHED', 'UNAVAILABLE', 'FAILED')),
    registry_name  text CHECK (registry_name IS NULL OR length(registry_name) BETWEEN 1 AND 160),
    simulated      boolean     NOT NULL,
    provider       varchar(64) NOT NULL,
    verified_at    timestamptz NOT NULL DEFAULT now(),
    -- A verified result always carries the registry's own name; anything else never does.
    CHECK ((status = 'VERIFIED') = (registry_name IS NOT NULL))
);
CREATE INDEX account_identity_verification_subject ON account_identity_verification (subject, verified_at DESC);

-- Append-only evidence. The single permitted change is statutory redaction of the personal fields.
CREATE FUNCTION account_identity_verification_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.subject, NEW.document_type, NEW.status, NEW.simulated, NEW.provider, NEW.verified_at)
       IS DISTINCT FROM (OLD.id, OLD.subject, OLD.document_type, OLD.status, OLD.simulated, OLD.provider, OLD.verified_at)
       OR NEW.document_hash <> 'REDACTED' OR NEW.document_last3 <> '***'
       OR (NEW.registry_name IS NOT NULL AND NEW.registry_name <> 'REDACTED')
    THEN RAISE EXCEPTION 'Identity verification evidence can only be redacted'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER account_identity_verification_guard BEFORE UPDATE ON account_identity_verification
    FOR EACH ROW EXECUTE FUNCTION account_identity_verification_guard();
CREATE TRIGGER account_identity_verification_no_delete BEFORE DELETE OR TRUNCATE ON account_identity_verification
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
