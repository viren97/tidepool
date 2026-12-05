-- Tidepool's own state (MVP.md §2): envs, the recipes they're rebuilt from, jobs with their steps, and events.
-- JSON payloads are stored as text; the server owns their shape.

-- One row per env. The namespace name is the env's id (MVP.md §3). Rows are kept after deletion (status DELETED)
-- so events and history stay readable.
CREATE TABLE envs (
    namespace        TEXT PRIMARY KEY CHECK (namespace ~ '^[a-z][a-z0-9-]{1,28}[a-z0-9]$'),
    owner            TEXT        NOT NULL,              -- Slack handle
    owner_email      TEXT,
    status           TEXT        NOT NULL CHECK (status IN (
                         'PENDING', 'RESOLVING', 'WAITING_FOR_BUILD', 'PROVISIONING', 'DEPLOYING', 'READY',
                         'UPDATING', 'FAILED', 'DELETING', 'DELETED', 'SLEEPING_DESTROYED')),
    status_detail    TEXT,                              -- current step, or why it failed
    schedule         TEXT        NOT NULL,
    recreate_morning BOOLEAN     NOT NULL DEFAULT FALSE,
    keep_until       TIMESTAMPTZ,
    expires_at       TIMESTAMPTZ NOT NULL,
    slack_channel    TEXT,
    slack_thread_ts  TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at       TIMESTAMPTZ,
    version          INTEGER     NOT NULL DEFAULT 0     -- optimistic locking
);
CREATE INDEX envs_owner_idx ON envs (owner) WHERE status <> 'DELETED';
CREATE INDEX envs_expires_idx ON envs (expires_at) WHERE status <> 'DELETED';

-- What an env is rebuilt from after an off-hours destroy (MVP.md §3.5): services with exact digests, data mode.
CREATE TABLE env_recipes (
    namespace  TEXT PRIMARY KEY REFERENCES envs (namespace),
    services   TEXT        NOT NULL,                    -- JSON: [{"name","tag","digest"}]
    data_mode  TEXT        NOT NULL CHECK (data_mode IN ('EMPTY', 'SEED')),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Each env action is a job (MVP.md §2): claimed with FOR UPDATE SKIP LOCKED, retried, resumed after restart.
CREATE TABLE jobs (
    id           BIGSERIAL PRIMARY KEY,
    namespace    TEXT        NOT NULL REFERENCES envs (namespace),
    kind         TEXT        NOT NULL CHECK (kind IN ('CREATE', 'REFRESH', 'EXTEND', 'DELETE', 'SLEEP', 'RECREATE')),
    status       TEXT        NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    params       TEXT        NOT NULL DEFAULT '{}',     -- JSON
    requested_by TEXT,
    attempts     INTEGER     NOT NULL DEFAULT 0,
    max_attempts INTEGER     NOT NULL DEFAULT 3,
    run_after    TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_by    TEXT,
    locked_at    TIMESTAMPTZ,
    error        TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at   TIMESTAMPTZ,
    finished_at  TIMESTAMPTZ
);
CREATE INDEX jobs_claim_idx ON jobs (run_after) WHERE status IN ('QUEUED', 'RUNNING');
CREATE INDEX jobs_namespace_idx ON jobs (namespace, id);

-- The steps of a job, in order. A retried or resumed job continues from its first step that isn't DONE.
CREATE TABLE job_steps (
    id          BIGSERIAL PRIMARY KEY,
    job_id      BIGINT      NOT NULL REFERENCES jobs (id) ON DELETE CASCADE,
    position    INTEGER     NOT NULL,
    name        TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'FAILED', 'SKIPPED')),
    detail      TEXT,
    error       TEXT,
    started_at  TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    UNIQUE (job_id, position)
);

-- Lifecycle events (MVP.md §7), for the UI (SSE), Slack threads and #tidepool-status. Also the audit trail.
CREATE TABLE events (
    id         BIGSERIAL PRIMARY KEY,
    namespace  TEXT        NOT NULL REFERENCES envs (namespace),
    type       TEXT        NOT NULL,                    -- created, waiting_for_build, ready, failed, ...
    message    TEXT        NOT NULL,
    data       TEXT,                                    -- JSON
    actor      TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX events_namespace_idx ON events (namespace, id);
