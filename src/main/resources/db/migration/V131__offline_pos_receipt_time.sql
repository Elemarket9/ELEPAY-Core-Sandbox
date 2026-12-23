-- Device-provided display metadata only; does not date settlement or accounting.
ALTER TABLE pos_order ADD COLUMN offline_till_sale_at timestamptz;
