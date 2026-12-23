-- Audit 2026-12-20, finding DB-2: the database must keep balances and approvals honest even for a session that
-- holds the application role (leaked credentials, SQL injection).
--
-- 1. A ledger account could be created with any opening balance (there was no INSERT guard), and a balance could
--    be changed without a journal entry from a pg_temp trigger function, because the guard only looked at
--    pg_trigger_depth(). Accounts now open at zero, and a balance changes only inside journal_entry_apply(), which
--    runs as the table owner (as journal_tx_in_progress_guard already requires since V89).
-- 2. A maker-checker proposal could be inserted already APPROVED with any reviewer, and an update could move its
--    merchant or expiry. Proposals now start PENDING with no reviewer, and those fields are frozen.

CREATE OR REPLACE FUNCTION journal_entry_apply() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public
AS $$
DECLARE
    account_currency char(3);
BEGIN
    UPDATE ledger_account SET balance = balance + NEW.amount
    WHERE id = NEW.account_id
    RETURNING currency INTO account_currency;
    IF account_currency IS DISTINCT FROM NEW.currency THEN
        RAISE EXCEPTION 'Entry currency % does not match account currency %', NEW.currency, account_currency
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION journal_entry_apply() FROM PUBLIC;

CREATE OR REPLACE FUNCTION ledger_account_guard() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, public
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.balance IS DISTINCT FROM 0 THEN
            RAISE EXCEPTION 'Ledger accounts open with a zero balance; balances change only through journal entries'
                USING ERRCODE = '55000';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Ledger accounts cannot be deleted' USING ERRCODE = '55000';
    END IF;
    IF NEW.id <> OLD.id OR NEW.code <> OLD.code OR NEW.owner_type <> OLD.owner_type
       OR NEW.owner_id IS DISTINCT FROM OLD.owner_id OR NEW.bucket <> OLD.bucket
       OR NEW.currency <> OLD.currency OR NEW.allow_negative <> OLD.allow_negative THEN
        RAISE EXCEPTION 'Ledger account identity is immutable' USING ERRCODE = '55000';
    END IF;
    IF pg_trigger_depth() < 2
       OR current_user IS DISTINCT FROM (
           SELECT pg_catalog.pg_get_userbyid(c.relowner) FROM pg_catalog.pg_class c WHERE c.oid = TG_RELID
       ) THEN
        RAISE EXCEPTION 'Balances change only through journal entries' USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER ledger_account_guard
    BEFORE INSERT OR UPDATE OR DELETE ON ledger_account
    FOR EACH ROW EXECUTE FUNCTION ledger_account_guard();

CREATE OR REPLACE FUNCTION enforce_maker_checker_dual_control() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog, public
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status IS DISTINCT FROM 'PENDING' OR NEW.reviewed_by IS NOT NULL OR NEW.reviewed_at IS NOT NULL
           OR NEW.executed_at IS NOT NULL THEN
            RAISE EXCEPTION 'Maker-checker proposals start PENDING with no reviewer' USING ERRCODE = '42501';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'Maker-checker proposal % is already finalized (%)', OLD.id, OLD.status
            USING ERRCODE = '55000';
    END IF;
    IF NEW.proposed_by <> OLD.proposed_by OR NEW.action_type <> OLD.action_type
       OR NEW.resource_type <> OLD.resource_type OR NEW.resource_id <> OLD.resource_id
       OR NEW.payload IS DISTINCT FROM OLD.payload
       OR NEW.merchant_id IS DISTINCT FROM OLD.merchant_id
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
       OR NEW.proposed_at IS DISTINCT FROM OLD.proposed_at THEN
        RAISE EXCEPTION 'Maker-checker proposal payload and proposer are immutable'
            USING ERRCODE = '55000';
    END IF;
    IF NEW.status = 'APPROVED' AND (NEW.reviewed_by IS NULL OR NEW.reviewed_by = OLD.proposed_by) THEN
        RAISE EXCEPTION 'Dual control violation: Maker (%) cannot approve their own proposal', OLD.proposed_by
            USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER maker_checker_proposal_guard
    BEFORE INSERT OR UPDATE ON maker_checker_proposal
    FOR EACH ROW EXECUTE FUNCTION enforce_maker_checker_dual_control();
