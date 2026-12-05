-- A recipe with no `--data` choice keeps each service's own `data` from tide.yaml: no env-wide mode.
ALTER TABLE env_recipes ALTER COLUMN data_mode DROP NOT NULL;
