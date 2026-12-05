-- When the env last came up (created, or recreated after a night asleep). The off-hours schedule
-- plans the next destroy from here; null means created_at.
ALTER TABLE envs ADD COLUMN awake_since timestamptz;
