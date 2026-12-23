-- Agent registry: who registered an agent and who approved it, so approval can require a second person.
ALTER TABLE agent_profile ADD COLUMN IF NOT EXISTS registered_by varchar(200);
ALTER TABLE agent_profile ADD COLUMN IF NOT EXISTS approved_by varchar(200);
ALTER TABLE agent_profile ADD COLUMN IF NOT EXISTS status_reason varchar(500);
