-- V9: alerts for a client's users (progress.md Phase 8, item 4 "then notifications").
--
-- A client says what it wants to be told about (rules); the processing engine's events and site visits are matched
-- against the rules as they are stored, and each match becomes one alert that the client's users read under the
-- bell. Nothing here sends e-mail or SMS: that needs a delivery service (decision O-10) and would read the same
-- alerts.

-- ------------------------------------------------------------------ rules

-- What a client wants to be told about, and who of its users sees it.
--   kind        what happened. SITE_ARRIVAL and SITE_DEPARTURE come from site visits, the rest from events:
--               OVERSPEED (server-detected or tracker-reported), HARSH_DRIVING (acceleration, braking, cornering),
--               TRACKER_SILENT (the OFFLINE event), POWER_UNPLUG, DRIVER_TAG (unknown tag, or a trip with no tag).
--   geofence_id only for the two site kinds; null means any site
--   vehicle_id  null means any vehicle
--   audience    EVERYONE (all the client's users), DISPATCH (administrators and dispatchers), ADMINS, or
--               ME (only the user who made the rule)
--   active_from a rule tells of what happens after it was made or switched on again, never of the past
CREATE TABLE notify_rule (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   bigint      NOT NULL REFERENCES tenant (id),
    kind        text        NOT NULL CHECK (kind IN ('SITE_ARRIVAL', 'SITE_DEPARTURE', 'OVERSPEED', 'HARSH_DRIVING',
                                'TRACKER_SILENT', 'POWER_UNPLUG', 'DRIVER_TAG')),
    geofence_id bigint,
    vehicle_id  bigint,
    audience    text        NOT NULL CHECK (audience IN ('EVERYONE', 'DISPATCH', 'ADMINS', 'ME')),
    enabled     boolean     NOT NULL DEFAULT true,
    active_from timestamptz NOT NULL DEFAULT now(),
    created_by  bigint REFERENCES app_user (id),
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CHECK (geofence_id IS NULL OR kind IN ('SITE_ARRIVAL', 'SITE_DEPARTURE')),
    CHECK (audience <> 'ME' OR created_by IS NOT NULL),
    FOREIGN KEY (tenant_id, geofence_id) REFERENCES geofence (tenant_id, id),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle (tenant_id, id) ON DELETE CASCADE
);
-- The same rule is not made twice; each user may have their own copy of a personal one.
CREATE UNIQUE INDEX notify_rule_once ON notify_rule (tenant_id, kind, COALESCE(geofence_id, 0), COALESCE(vehicle_id, 0),
    audience, (CASE WHEN audience = 'ME' THEN created_by ELSE 0 END));

-- Every client starts with the alerts nobody should have to ask for. They count from this moment.
INSERT INTO notify_rule (tenant_id, kind, audience)
SELECT t.id, r.kind, r.audience
FROM tenant t
CROSS JOIN (VALUES ('OVERSPEED', 'EVERYONE'), ('TRACKER_SILENT', 'DISPATCH'), ('POWER_UNPLUG', 'DISPATCH')) AS r (kind, audience);

-- ------------------------------------------------------------------ alerts

-- One row per thing that happened and matched at least one rule, however many rules it matched.
--   audience    the widest audience among the matching shared rules; NONE when only personal rules matched
--   user_ids    the makers of the matching personal rules
--   dedupe_key  the natural key of what happened (tracker, kind, time), so a replay of the same positions, which
--               writes the same events and visits again, never tells anyone twice
--   data        what the alert says, as it was at that moment (registration, site, speeds): a later rename does
--               not rewrite history
CREATE TABLE notification (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   bigint      NOT NULL REFERENCES tenant (id),
    kind        text        NOT NULL,
    audience    text        NOT NULL CHECK (audience IN ('EVERYONE', 'DISPATCH', 'ADMINS', 'NONE')),
    user_ids    bigint[]    NOT NULL DEFAULT '{}',
    vehicle_id  bigint,
    geofence_id bigint,
    device_id   bigint      NOT NULL,
    occurred_at timestamptz NOT NULL,
    dedupe_key  text        NOT NULL,
    data        jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, dedupe_key)
);
CREATE INDEX notification_tenant_newest ON notification (tenant_id, id DESC);
-- "Was this vehicle's driver already reported for the same thing a moment ago?"
CREATE INDEX notification_recent ON notification (tenant_id, kind, vehicle_id, occurred_at);
CREATE INDEX notification_created ON notification (created_at);

-- How far each user has read: every alert up to this id counts as seen.
CREATE TABLE notification_seen (
    user_id    bigint PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
    tenant_id  bigint      NOT NULL REFERENCES tenant (id),
    seen_up_to bigint      NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- ------------------------------------------------------------------ queue

-- "This new event or visit may be worth an alert." Appended by the triggers below in the same transaction as the
-- row itself, so processing never waits for the matching; the dispatcher takes the rows, reads what they point at
-- and deletes them. `at` is the event's start or the visit's arrival: with the tracker (and the type or site) it
-- is that row's natural key.
CREATE TABLE notify_queue (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   bigint      NOT NULL,
    source      text        NOT NULL CHECK (source IN ('EVENT', 'ARRIVAL', 'DEPARTURE')),
    device_id   bigint      NOT NULL,
    event_type  text,
    geofence_id bigint,
    at          timestamptz NOT NULL,
    queued_at   timestamptz NOT NULL DEFAULT now()
);

-- Runs with the owner's rights, like report_mark_dirty(): no other role needs any right on the queue.
-- Old rows are left out here already (a site made with a year of history writes thousands of past visits, none of
-- which is news); the dispatcher applies the exact age limit. A silent tracker is the exception: its event starts
-- at the last record received, however long ago that was.
CREATE FUNCTION notify_enqueue() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    IF TG_TABLE_NAME = 'event' THEN
        IF NEW.type = 'OFFLINE' OR COALESCE(NEW.end_time, NEW.start_time) > now() - interval '3 days' THEN
            INSERT INTO notify_queue (tenant_id, source, device_id, event_type, at)
            VALUES (NEW.tenant_id, 'EVENT', NEW.device_id, NEW.type, NEW.start_time);
        END IF;
    ELSE
        IF TG_OP = 'INSERT' AND NEW.enter_time > now() - interval '3 days' THEN
            INSERT INTO notify_queue (tenant_id, source, device_id, geofence_id, at)
            VALUES (NEW.tenant_id, 'ARRIVAL', NEW.device_id, NEW.geofence_id, NEW.enter_time);
        END IF;
        IF NEW.exit_time IS NOT NULL AND NEW.exit_time > now() - interval '3 days'
           AND (TG_OP = 'INSERT' OR OLD.exit_time IS NULL) THEN
            INSERT INTO notify_queue (tenant_id, source, device_id, geofence_id, at)
            VALUES (NEW.tenant_id, 'DEPARTURE', NEW.device_id, NEW.geofence_id, NEW.enter_time);
        END IF;
    END IF;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION notify_enqueue() FROM PUBLIC;

-- Only new rows: a replay writes an existing event or visit again as an update, which queues nothing.
CREATE TRIGGER event_notify AFTER INSERT ON event
    FOR EACH ROW EXECUTE FUNCTION notify_enqueue();
CREATE TRIGGER visit_notify_insert AFTER INSERT ON geofence_visit
    FOR EACH ROW EXECUTE FUNCTION notify_enqueue();
CREATE TRIGGER visit_notify_exit AFTER UPDATE OF exit_time ON geofence_visit
    FOR EACH ROW WHEN (OLD.exit_time IS NULL AND NEW.exit_time IS NOT NULL) EXECUTE FUNCTION notify_enqueue();

-- ------------------------------------------------------------------ row-level security

ALTER TABLE notify_rule ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notify_rule
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE notification ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notification
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE notification_seen ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notification_seen
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

-- ------------------------------------------------------------------ grants

-- Clients manage their rules and their own reading position; alerts are written only by the dispatcher.
GRANT SELECT, INSERT, UPDATE, DELETE ON notify_rule TO ift_app;
GRANT SELECT ON notification TO ift_app;
GRANT SELECT, INSERT, UPDATE ON notification_seen TO ift_app;
-- notify_queue: deliberately no grant to ift_app.

GRANT SELECT, INSERT, UPDATE, DELETE ON notify_rule, notification, notification_seen, notify_queue TO ift_system;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ift_app, ift_system;
