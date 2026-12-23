-- A borrower must accept the contract terms before money is disbursed; record who, when and which terms.
ALTER TABLE loan_contract ADD COLUMN IF NOT EXISTS accepted_at timestamptz;
ALTER TABLE loan_contract ADD COLUMN IF NOT EXISTS accepted_by text;
ALTER TABLE loan_contract ADD COLUMN IF NOT EXISTS accepted_terms_sha256 varchar(64);
ALTER TABLE loan_contract ADD COLUMN IF NOT EXISTS disbursed_by text;
-- Who declined an application, and why.
ALTER TABLE loan_application ADD COLUMN IF NOT EXISTS declined_by text;
