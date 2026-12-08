-- The requester's Slack timezone, for schedules whose timezone is `requester` (MVP.md §3.5).
ALTER TABLE envs ADD COLUMN owner_tz text;
