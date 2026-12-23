-- Audit 2026-12-20, finding RECON-1: suspense clearing and fuzzy-match approval compared maker and checker only as a
-- hash of the sign-in subject, so one person signed in two ways (native e-mail and identity provider) could approve
-- their own proposal, and the grantor and cooling checks of the maker-checker queue were never applied.
-- Every identifier of the maker (subject, e-mail, uid), one per line, is now kept for the approval check.
ALTER TABLE suspense_item ADD COLUMN IF NOT EXISTS proposer_identities text;
ALTER TABLE statement_upload ADD COLUMN IF NOT EXISTS uploader_identities text;
