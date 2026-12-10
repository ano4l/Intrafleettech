-- Telemetry: positions (TimescaleDB hypertable), latest position per device, raw gateway messages, quarantine,
-- readings seen per device, and the reconciliation tailer's cursor. Contract: progress.md sections 3.1 to 3.4.

CREATE SEQUENCE position_ingest_seq;

CREATE TABLE position (
    tenant_id      bigint           NOT NULL,
    device_id      bigint           NOT NULL,
    vehicle_id     bigint,
    device_time    timestamptz      NOT NULL,
    server_time    timestamptz      NOT NULL,
    -- Ever-increasing insert order: "what is new". device_time is "when it happened".
    ingest_seq     bigint           NOT NULL DEFAULT nextval('position_ingest_seq'),
    inserted_at    timestamptz      NOT NULL DEFAULT now(),
    lat            double precision,
    lon            double precision,
    altitude_m     int,
    speed_kmh      real             NOT NULL,
    course         smallint,
    satellites     smallint,
    fix_valid      boolean          NOT NULL,
    event_io_id    int              NOT NULL DEFAULT 0,
    priority       smallint,
    ignition       boolean,
    movement       boolean,
    odometer_m     bigint,
    ext_voltage_mv int,
    -- Every other reading, by semantic key (progress.md section 3.2); unknown ones as io_<AVL id>.
    readings       jsonb            NOT NULL DEFAULT '{}'::jsonb,
    source         text             NOT NULL,
    source_ref     text
);
SELECT create_hypertable('position', by_range('device_time', INTERVAL '7 days'));
-- Duplicates are normal (trackers resend after timeouts): inserts use ON CONFLICT DO NOTHING on this key.
CREATE UNIQUE INDEX position_natural_key ON position (device_id, device_time, event_io_id);
CREATE INDEX position_device_seq ON position (device_id, ingest_seq);
CREATE INDEX position_tenant_vehicle_time ON position (tenant_id, vehicle_id, device_time DESC);

-- Latest record per device. Updated only when the incoming device_time is newer, so a late backlog never moves it back.
CREATE TABLE device_latest (
    device_id   bigint PRIMARY KEY REFERENCES device (id),
    tenant_id   bigint           NOT NULL,
    vehicle_id  bigint,
    device_time timestamptz      NOT NULL,
    server_time timestamptz      NOT NULL,
    lat         double precision,
    lon         double precision,
    -- device_time of the record that supplied lat/lon (the last valid fix)
    fix_time    timestamptz,
    speed_kmh   real,
    course      smallint,
    satellites  smallint,
    fix_valid   boolean          NOT NULL,
    ignition    boolean,
    movement    boolean,
    readings    jsonb            NOT NULL DEFAULT '{}'::jsonb,
    updated_at  timestamptz      NOT NULL DEFAULT now()
);
CREATE INDEX device_latest_tenant ON device_latest (tenant_id);

-- Which readings each device actually delivers (engine data is optional per vehicle).
CREATE TABLE device_io_seen (
    device_id    bigint      NOT NULL REFERENCES device (id),
    semantic_key text        NOT NULL,
    tenant_id    bigint      NOT NULL,
    first_seen   timestamptz NOT NULL,
    last_seen    timestamptz NOT NULL,
    sample_value jsonb,
    PRIMARY KEY (device_id, semantic_key)
);
CREATE INDEX device_io_seen_tenant ON device_io_seen (tenant_id);

-- The gateway's message exactly as received. System-only; kept 60 days for diagnosis and replay.
CREATE TABLE ingest_raw (
    received_at timestamptz NOT NULL DEFAULT now(),
    source      text        NOT NULL,
    imei        text,
    source_ref  text,
    payload     jsonb       NOT NULL
);
SELECT create_hypertable('ingest_raw', by_range('received_at', INTERVAL '1 day'));
SELECT add_retention_policy('ingest_raw', INTERVAL '60 days');
CREATE INDEX ingest_raw_imei ON ingest_raw (imei, received_at DESC);

-- Records that could not be stored as positions. System-only.
CREATE TABLE position_quarantine (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    received_at timestamptz NOT NULL DEFAULT now(),
    source      text        NOT NULL,
    imei        text,
    reason      text        NOT NULL,
    device_time timestamptz,
    payload     jsonb       NOT NULL
);
CREATE INDEX position_quarantine_received ON position_quarantine (received_at DESC);

-- Named cursors for background jobs (the reconciliation tailer's position in Traccar's table). System-only.
CREATE TABLE ingest_cursor (
    name       text PRIMARY KEY,
    value      bigint      NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- ------------------------------------------------------------------ row-level security

ALTER TABLE position ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON position
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE device_latest ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON device_latest
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE device_io_seen ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON device_io_seen
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

-- ------------------------------------------------------------------ client access to positions
--
-- TimescaleDB keeps position rows in chunk tables that copy the hypertable's grants but not its row-level security,
-- so a role granted SELECT on position could read every tenant's rows by naming a chunk directly. The API role
-- therefore gets no grant on position (so none on its chunks) and reads through this view instead. The view runs
-- with its owner's rights and filters on the transaction's tenant; with no tenant set it returns nothing.
CREATE VIEW position_tenant WITH (security_barrier) AS
SELECT tenant_id, device_id, vehicle_id, device_time, server_time, ingest_seq, inserted_at, lat, lon, altitude_m,
       speed_kmh, course, satellites, fix_valid, event_io_id, priority, ignition, movement, odometer_m,
       ext_voltage_mv, readings, source, source_ref
FROM position
WHERE tenant_id = app_current_tenant();

-- ------------------------------------------------------------------ grants

GRANT SELECT ON position_tenant, device_latest, device_io_seen TO ift_app;
-- position (hypertable): deliberately no grant to ift_app; see position_tenant above.
-- ingest_raw, position_quarantine, ingest_cursor: deliberately no grant to ift_app.

GRANT SELECT, INSERT, UPDATE, DELETE ON
    position, device_latest, device_io_seen, ingest_raw, position_quarantine, ingest_cursor
    TO ift_system;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ift_system;
