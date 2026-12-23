-- Beneficial owners can exert significant control without an equity holding.
ALTER TABLE merchant_kyb_person ADD COLUMN significant_control boolean NOT NULL DEFAULT false;
