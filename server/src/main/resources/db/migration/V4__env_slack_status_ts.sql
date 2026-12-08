-- The env's first line in #tidepool-status; later events of the env are replies in its thread (MVP.md §7).
ALTER TABLE envs ADD COLUMN slack_status_ts text;
