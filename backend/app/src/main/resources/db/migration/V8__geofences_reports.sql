-- Phase 8, items 4 and 5 (progress.md): sites (geofences) with the visits vehicles make to them, and a daily
-- rollup that reports read instead of adding up trips and events on every request.

-- ---------------------------------------------------------------------------------------------------------------
-- Clients: the time zone a "day" in a report is counted in, and whether reports may be summarised by an AI model.
-- ---------------------------------------------------------------------------------------------------------------
ALTER TABLE tenant ADD COLUMN timezone text NOT NULL DEFAULT 'Africa/Harare';
-- Off until staff switch it on for the client: a summary sends the client's report figures to the AI provider.
ALTER TABLE tenant ADD COLUMN ai_reports boolean NOT NULL DEFAULT false;

-- ---------------------------------------------------------------------------------------------------------------
-- Sites. A circle (centre and radius) or a polygon (corner points). Geometry is checked by the application, which
-- also decides whether a position is inside: the database image has no PostGIS, and a client has tens of sites,
-- not thousands.
-- ---------------------------------------------------------------------------------------------------------------
CREATE TABLE geofence (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id    bigint           NOT NULL REFERENCES tenant (id),
    name         text             NOT NULL CHECK (length(btrim(name)) > 0),
    category     text             NOT NULL DEFAULT 'OTHER'
        CHECK (category IN ('DEPOT', 'CUSTOMER', 'FUEL', 'BORDER', 'RESTRICTED', 'OTHER')),
    shape        text             NOT NULL CHECK (shape IN ('CIRCLE', 'POLYGON')),
    center_lat   double precision,
    center_lon   double precision,
    radius_m     int CHECK (radius_m BETWEEN 25 AND 100000),
    -- Polygon corners as [[lat, lon], ...], not closed (the last corner joins the first).
    points       jsonb,
    -- The box around the shape, so most positions are ruled out with four comparisons.
    min_lat      double precision NOT NULL,
    max_lat      double precision NOT NULL,
    min_lon      double precision NOT NULL,
    max_lon      double precision NOT NULL,
    -- Positions before active_from and from active_until on are not tested against the site. Removing a site sets
    -- active_until: its past visits stay, and a replay of old positions gives the same visits again.
    active_from  timestamptz      NOT NULL DEFAULT now(),
    active_until timestamptz,
    created_by   bigint REFERENCES app_user (id),
    created_at   timestamptz      NOT NULL DEFAULT now(),
    updated_at   timestamptz      NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    CHECK (active_until IS NULL OR active_until >= active_from),
    CHECK ((shape = 'CIRCLE' AND center_lat IS NOT NULL AND center_lon IS NOT NULL AND radius_m IS NOT NULL
            AND points IS NULL)
        OR (shape = 'POLYGON' AND points IS NOT NULL AND jsonb_typeof(points) = 'array'
            AND center_lat IS NULL AND center_lon IS NULL AND radius_m IS NULL))
);
CREATE UNIQUE INDEX geofence_name ON geofence (tenant_id, lower(name)) WHERE active_until IS NULL;
CREATE INDEX geofence_tenant ON geofence (tenant_id);

-- One stay of a vehicle at a site. Natural key (device_id, geofence_id, enter_time), written by the processing
-- engine like trips and events: a replay writes the same visit to the same row.
CREATE TABLE geofence_visit (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   bigint      NOT NULL REFERENCES tenant (id),
    geofence_id bigint      NOT NULL,
    vehicle_id  bigint,
    device_id   bigint      NOT NULL REFERENCES device (id),
    enter_time  timestamptz NOT NULL,
    -- Null while the vehicle is still there.
    exit_time   timestamptz,
    generation  bigint      NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (device_id, geofence_id, enter_time),
    CHECK (exit_time IS NULL OR exit_time >= enter_time),
    FOREIGN KEY (tenant_id, geofence_id) REFERENCES geofence (tenant_id, id),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle (tenant_id, id)
);
CREATE INDEX geofence_visit_tenant_time ON geofence_visit (tenant_id, enter_time DESC);
CREATE INDEX geofence_visit_site_time ON geofence_visit (tenant_id, geofence_id, enter_time DESC);
CREATE INDEX geofence_visit_open ON geofence_visit (tenant_id, geofence_id) WHERE exit_time IS NULL;

-- ---------------------------------------------------------------------------------------------------------------
-- Reports. Each day (in the client's time zone) of closed trips and driving events is added up twice: once per
-- vehicle and once per driver. A report then reads one short row per vehicle and day instead of every trip and
-- event, with nothing to count twice: a row with trips > 0 is one active day of that vehicle or driver.
-- ---------------------------------------------------------------------------------------------------------------
CREATE TABLE report_vehicle_day (
    tenant_id            bigint NOT NULL REFERENCES tenant (id),
    day                  date   NOT NULL,
    vehicle_id           bigint NOT NULL,
    trips                int    NOT NULL DEFAULT 0,
    distance_m           bigint NOT NULL DEFAULT 0,
    -- Ignition-on time of the trips, idling included; idle_s is the idling part.
    duration_s           int    NOT NULL DEFAULT 0,
    idle_s               int    NOT NULL DEFAULT 0,
    max_speed_kmh        real   NOT NULL DEFAULT 0,
    last_end             timestamptz,
    overspeed_count      int    NOT NULL DEFAULT 0,
    overspeed_s          int    NOT NULL DEFAULT 0,
    -- The most any overspeed of the day went over its limit, km/h: finds the period's worst episodes without
    -- reading every event.
    overspeed_worst_over real,
    harsh_acceleration   int    NOT NULL DEFAULT 0,
    harsh_braking        int    NOT NULL DEFAULT 0,
    harsh_cornering      int    NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant_id, day, vehicle_id)
);

-- The same per driver; driver_id 0 stands for "no driver identified".
CREATE TABLE report_driver_day (
    tenant_id            bigint NOT NULL REFERENCES tenant (id),
    day                  date   NOT NULL,
    driver_id            bigint NOT NULL,
    trips                int    NOT NULL DEFAULT 0,
    distance_m           bigint NOT NULL DEFAULT 0,
    duration_s           int    NOT NULL DEFAULT 0,
    idle_s               int    NOT NULL DEFAULT 0,
    max_speed_kmh        real   NOT NULL DEFAULT 0,
    last_end             timestamptz,
    overspeed_count      int    NOT NULL DEFAULT 0,
    overspeed_s          int    NOT NULL DEFAULT 0,
    overspeed_worst_over real,
    harsh_acceleration   int    NOT NULL DEFAULT 0,
    harsh_braking        int    NOT NULL DEFAULT 0,
    harsh_cornering      int    NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant_id, day, driver_id)
);

-- "This client's day must be added up again." Appended by the triggers below in the same transaction as the
-- change that made it necessary, so a change and its mark become visible together; the rollup job deletes the
-- marks it can see and then adds up those days. Rows are only ever inserted and deleted: no two writers wait on
-- each other here.
CREATE TABLE report_dirty (
    id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id bigint NOT NULL,
    day       date   NOT NULL
);
-- A day that is added up takes all its marks with it, however many rows changed.
CREATE INDEX report_dirty_day ON report_dirty (tenant_id, day);

-- Runs with the owner's rights: the API role changes trip.driver_id (a tag is given its driver) and must not
-- need any right on report_dirty or on other clients' rows to do so.
CREATE FUNCTION report_mark_dirty() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp
AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        INSERT INTO report_dirty (tenant_id, day)
        SELECT OLD.tenant_id, (OLD.start_time AT TIME ZONE t.timezone)::date FROM tenant t WHERE t.id = OLD.tenant_id;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        INSERT INTO report_dirty (tenant_id, day)
        SELECT NEW.tenant_id, (NEW.start_time AT TIME ZONE t.timezone)::date FROM tenant t WHERE t.id = NEW.tenant_id;
    END IF;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION report_mark_dirty() FROM PUBLIC;

-- Only closed trips are counted, so a trip in progress (rewritten every few seconds) marks nothing until it ends.
CREATE TRIGGER trip_report_insert AFTER INSERT ON trip
    FOR EACH ROW WHEN (NEW.status = 'CLOSED') EXECUTE FUNCTION report_mark_dirty();
CREATE TRIGGER trip_report_update AFTER UPDATE ON trip
    FOR EACH ROW WHEN (NEW.status = 'CLOSED' OR OLD.status = 'CLOSED') EXECUTE FUNCTION report_mark_dirty();
CREATE TRIGGER trip_report_delete AFTER DELETE ON trip
    FOR EACH ROW WHEN (OLD.status = 'CLOSED') EXECUTE FUNCTION report_mark_dirty();

CREATE TRIGGER event_report_insert AFTER INSERT ON event
    FOR EACH ROW WHEN (NEW.type IN ('OVERSPEED', 'DEVICE_OVERSPEED', 'HARSH_ACCELERATION', 'HARSH_BRAKING',
                                    'HARSH_CORNERING'))
    EXECUTE FUNCTION report_mark_dirty();
-- Acknowledging an event changes nothing a report counts.
CREATE TRIGGER event_report_update AFTER UPDATE OF tenant_id, vehicle_id, driver_id, start_time, end_time, payload,
    merged_into ON event
    FOR EACH ROW WHEN (NEW.type IN ('OVERSPEED', 'DEVICE_OVERSPEED', 'HARSH_ACCELERATION', 'HARSH_BRAKING',
                                    'HARSH_CORNERING'))
    EXECUTE FUNCTION report_mark_dirty();
CREATE TRIGGER event_report_delete AFTER DELETE ON event
    FOR EACH ROW WHEN (OLD.type IN ('OVERSPEED', 'DEVICE_OVERSPEED', 'HARSH_ACCELERATION', 'HARSH_BRAKING',
                                    'HARSH_CORNERING'))
    EXECUTE FUNCTION report_mark_dirty();

-- Everything stored so far is added up by the first run of the rollup job.
INSERT INTO report_dirty (tenant_id, day)
SELECT DISTINCT x.tenant_id, (x.start_time AT TIME ZONE t.timezone)::date
FROM (SELECT tenant_id, start_time FROM trip WHERE status = 'CLOSED'
      UNION ALL
      SELECT tenant_id, start_time FROM event) x
JOIN tenant t ON t.id = x.tenant_id;

-- Adding a day up and the trips export read a client's trips by time across all vehicles.
CREATE INDEX trip_tenant_time ON trip (tenant_id, start_time DESC);

-- What an AI summary said about a report, kept so the same question about the same figures is paid for once.
CREATE TABLE report_insight (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  bigint      NOT NULL REFERENCES tenant (id),
    -- Hash of the model, the instructions, the figures sent and the question.
    cache_key  text        NOT NULL,
    from_day   date        NOT NULL,
    to_day     date        NOT NULL,
    question   text,
    model      text        NOT NULL,
    answer     text        NOT NULL,
    input_tokens  int,
    output_tokens int,
    created_by bigint REFERENCES app_user (id),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, cache_key)
);
CREATE INDEX report_insight_tenant_time ON report_insight (tenant_id, created_at DESC);

-- ------------------------------------------------------------------ row-level security

ALTER TABLE geofence ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON geofence
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE geofence_visit ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON geofence_visit
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE report_vehicle_day ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON report_vehicle_day
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE report_driver_day ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON report_driver_day
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE report_insight ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON report_insight
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

-- ------------------------------------------------------------------ grants

-- Clients manage their sites; they read visits and the rollup and change neither. The time zone and the AI
-- switch are columns of tenant, which clients can only read.
GRANT SELECT, INSERT, UPDATE ON geofence TO ift_app;
GRANT SELECT ON geofence_visit, report_vehicle_day, report_driver_day TO ift_app;
GRANT SELECT, INSERT ON report_insight TO ift_app;
-- report_dirty: deliberately no grant to ift_app.

GRANT SELECT, INSERT, UPDATE, DELETE ON
    geofence, geofence_visit, report_vehicle_day, report_driver_day, report_dirty, report_insight
    TO ift_system;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ift_app, ift_system;
