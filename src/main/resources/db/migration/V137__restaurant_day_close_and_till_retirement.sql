-- V137: restaurant audit 2026-12-20.

-- A retired till keeps its row for history; its serial number can be registered again (a repaired or resold device).
ALTER TABLE pos_terminal DROP CONSTRAINT IF EXISTS pos_terminal_serial_number_key;
CREATE UNIQUE INDEX IF NOT EXISTS uq_pos_terminal_serial_live
    ON pos_terminal(serial_number) WHERE status <> 'REVOKED';

-- When a payment was given back, so the day it left the drawer is counted, not the day it came in.
ALTER TABLE pos_tender_payment ADD COLUMN IF NOT EXISTS refunded_at timestamptz;
