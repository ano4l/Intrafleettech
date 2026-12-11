-- Operations (progress.md P6-3, P6-4): what the platform knows about its own health.

-- One row per alert that has ever fired. "firing" with "since" is the current state; notified_at is when the
-- current state was last reported, null while a report is still owed (the channel was unreachable).
CREATE TABLE ops_alert (
    key         text PRIMARY KEY,
    firing      boolean     NOT NULL,
    since       timestamptz NOT NULL,
    title       text        NOT NULL,
    detail      text        NOT NULL,
    notified_at timestamptz,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- Written by the backup job (deploy/backup), which connects as the database superuser; the application only reads
-- it. A dump is taken before its own row is written, so a restored database ends one run earlier.
CREATE TABLE backup_run (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    started_at  timestamptz NOT NULL,
    finished_at timestamptz NOT NULL DEFAULT now(),
    ok          boolean     NOT NULL,
    bytes       bigint,
    detail      text
);
CREATE INDEX backup_run_finished ON backup_run (finished_at DESC);

-- Staff only: deliberately no grant to ift_app.
GRANT SELECT, INSERT, UPDATE ON ops_alert TO ift_system;
GRANT SELECT ON backup_run TO ift_system;
