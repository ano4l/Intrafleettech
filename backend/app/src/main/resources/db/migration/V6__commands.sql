-- Text commands sent to trackers (progress.md P5-5), and the audit trail of every one of them.
--
-- A command is QUEUED until its tracker is connected, then SENT down the tracker's open connection through Traccar.
-- The tracker's reply arrives through ingest like a position and is matched here: ANSWERED. A tracker that never
-- answers leaves NO_REPLY; one that never connects before expires_at leaves EXPIRED.
-- One command per tracker is in flight at a time: a tracker's replies carry no reference to the command they answer.

CREATE TABLE command_log (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- The tracker's owner when the command was queued (the internal tenant for a tracker in stock).
    tenant_id    bigint      NOT NULL REFERENCES tenant (id),
    device_id    bigint      NOT NULL REFERENCES device (id),
    user_id      bigint      REFERENCES app_user (id),
    command      text        NOT NULL CHECK (length(command) BETWEEN 1 AND 500),
    status       text        NOT NULL DEFAULT 'QUEUED'
                             CHECK (status IN ('QUEUED', 'SENT', 'ANSWERED', 'NO_REPLY', 'EXPIRED', 'CANCELLED')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    sent_at      timestamptz,
    response     text,
    -- Traccar's receive time of the reply: the same reply read again (forwarder, then tailer) is recognised by it.
    responded_at timestamptz,
    -- Why it has not gone out yet, or why it was cancelled.
    note         text
);
CREATE INDEX command_log_device ON command_log (device_id, id DESC);
CREATE INDEX command_log_open ON command_log (device_id) WHERE status IN ('QUEUED', 'SENT');

-- Staff only: deliberately no grant to ift_app.
GRANT SELECT, INSERT, UPDATE ON command_log TO ift_system;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ift_app, ift_system;
