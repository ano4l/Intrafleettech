-- Changes from the December 2026 audit (progress.md, change log 2026-12-10).

-- ---------------------------------------------------------------------------------------------------------------
-- Sessions that can be cut off at once.
-- Access and refresh tokens carry the user's token_version; changing a password, role or status raises it, which
-- ends every session of that user on their next request.
-- ---------------------------------------------------------------------------------------------------------------
ALTER TABLE app_user ADD COLUMN token_version int NOT NULL DEFAULT 0;
-- Start of the window in which failed_logins is counted, so old failures expire.
ALTER TABLE app_user ADD COLUMN failed_since timestamptz;

ALTER TABLE refresh_token ADD COLUMN token_version int NOT NULL DEFAULT 0;
-- A login session ends here however often its refresh token is rotated.
ALTER TABLE refresh_token ADD COLUMN family_expires_at timestamptz NOT NULL DEFAULT (now() + interval '30 days');

-- ---------------------------------------------------------------------------------------------------------------
-- Quarantine keeps each bad record once per reason, however often it is delivered again and by whichever feeder:
-- the forwarder and the tailer both bring every record, and a tracker resends what was not acknowledged. Where it
-- came from and when the gateway received it are therefore left out of what makes two payloads the same.
-- ---------------------------------------------------------------------------------------------------------------
ALTER TABLE position_quarantine ADD COLUMN payload_hash text GENERATED ALWAYS AS (md5((
    CASE WHEN jsonb_typeof(payload) = 'object' THEN payload - 'source' - 'sourceRef' - 'serverTime' ELSE payload END
)::text)) STORED;
DELETE FROM position_quarantine q USING position_quarantine older
WHERE older.reason = q.reason AND COALESCE(older.imei, '') = COALESCE(q.imei, '')
  AND older.payload_hash = q.payload_hash AND older.id < q.id;
CREATE UNIQUE INDEX position_quarantine_once ON position_quarantine (reason, COALESCE(imei, ''), payload_hash);

-- ---------------------------------------------------------------------------------------------------------------
-- Assignment history cannot overlap: a tracker belongs to one client at any moment, and a vehicle carries one
-- tracker at any moment (two would interleave their positions into one track). The application checks both; these
-- make it impossible whatever the application does.
-- ---------------------------------------------------------------------------------------------------------------
CREATE EXTENSION IF NOT EXISTS btree_gist;
ALTER TABLE device_assignment ADD CONSTRAINT device_assignment_one_owner_at_a_time
    EXCLUDE USING gist (device_id WITH =, tstzrange(valid_from, valid_to) WITH &&);
ALTER TABLE device_assignment ADD CONSTRAINT device_assignment_one_tracker_per_vehicle
    EXCLUDE USING gist (vehicle_id WITH =, tstzrange(valid_from, valid_to) WITH &&) WHERE (vehicle_id IS NOT NULL);
