-- A permanent lookup token for one checkout. Reopening a till bill returns the same token.
CREATE TABLE ussd_pos_bill_code (
    checkout_id uuid PRIMARY KEY REFERENCES checkout(id) ON DELETE CASCADE,
    bill_code varchar(12) NOT NULL UNIQUE CHECK (bill_code ~ '^[1-9][0-9]{11}$')
);
