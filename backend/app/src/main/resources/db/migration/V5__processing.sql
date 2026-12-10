-- Phase 3: the processing engine (progress.md, Phase 3). Positions are folded, per tracker and in device-time
-- order, into trips, events and a vehicle status. Everything derived can be rebuilt from the positions.

-- ---------------------------------------------------------------------------------------------------------------
-- Trackers: when data last arrived (device.last_seen is the newest record's own time, which says nothing about
-- arrival when a backlog is uploaded), and two settings staff can change per tracker.
-- ---------------------------------------------------------------------------------------------------------------
ALTER TABLE device ADD COLUMN last_received_at timestamptz;
UPDATE device d SET last_received_at = l.updated_at FROM device_latest l WHERE l.device_id = d.id;
-- Silence longer than this means OFFLINE; null takes the application default (twice the parked reporting interval
-- plus the send interval).
ALTER TABLE device ADD COLUMN offline_after_s int CHECK (offline_after_s BETWEEN 1 AND 2592000);
-- Where "ignition" comes from. AUTO: the ignition reading (AVL 239) once the tracker has delivered it, movement
-- (AVL 240) until then. MOVEMENT: for trackers whose ignition wire is not connected.
ALTER TABLE device ADD COLUMN ignition_source text NOT NULL DEFAULT 'AUTO'
    CHECK (ignition_source IN ('AUTO', 'IGNITION', 'MOVEMENT'));

-- ---------------------------------------------------------------------------------------------------------------
-- Live row: what the engine knows after the newest record it has processed.
-- ---------------------------------------------------------------------------------------------------------------
ALTER TABLE device_latest ADD COLUMN status text CHECK (status IN ('MOVING', 'IDLING', 'PARKED', 'NO_GPS'));
ALTER TABLE device_latest ADD COLUMN status_since timestamptz;
-- Set by the scheduled check when nothing has arrived for too long; cleared when data arrives. While it is set the
-- vehicle is shown as OFFLINE whatever "status" says.
ALTER TABLE device_latest ADD COLUMN offline_since timestamptz;
-- The tag presented now. Who holds it is looked up when the row is read, so giving a tag its driver shows at once.
ALTER TABLE device_latest ADD COLUMN driver_tag text;

-- ---------------------------------------------------------------------------------------------------------------
-- Engine state. System-only.
-- ---------------------------------------------------------------------------------------------------------------
-- One row per tracker: how far the engine has got and the state it carries forward. The row is also the lock that
-- lets one worker at a time process a tracker.
CREATE TABLE device_state (
    device_id          bigint PRIMARY KEY REFERENCES device (id),
    -- Every position with ingest_seq up to this has been taken into account.
    last_processed_seq bigint      NOT NULL DEFAULT 0,
    -- The last position folded, as (device_time, event_io_id). Positions after it have not been folded yet.
    frontier_time      timestamptz,
    frontier_event     int,
    state_version      int         NOT NULL,
    state              jsonb       NOT NULL,
    last_checkpoint_at timestamptz,
    -- Raised by every rewind; rows the rewind writes carry it, rows it no longer produces are removed by it.
    generation         bigint      NOT NULL DEFAULT 0,
    rewinds            bigint      NOT NULL DEFAULT 0,
    updated_at         timestamptz NOT NULL DEFAULT now()
);

-- The state as it was before the first position at or after "boundary". A late record rewinds to the newest
-- checkpoint at or before it instead of to the beginning.
CREATE TABLE device_checkpoint (
    device_id     bigint      NOT NULL REFERENCES device (id),
    boundary      timestamptz NOT NULL,
    state_version int         NOT NULL,
    state         jsonb       NOT NULL,
    PRIMARY KEY (device_id, boundary)
);

-- "Derive this tracker again from here": written when stored positions change owner (a backdated assignment),
-- when a setting that shapes trips changes, or by staff. from_time null means from the beginning.
CREATE TABLE processing_request (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    device_id  bigint      NOT NULL REFERENCES device (id),
    from_time  timestamptz,
    reason     text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX processing_request_device ON processing_request (device_id);

-- ---------------------------------------------------------------------------------------------------------------
-- Trips. Natural key (device_id, start_time): a replay writes the same trip to the same row.
-- ---------------------------------------------------------------------------------------------------------------
CREATE TABLE trip (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       bigint           NOT NULL REFERENCES tenant (id),
    vehicle_id      bigint,
    device_id       bigint           NOT NULL REFERENCES device (id),
    -- The tag presented for the trip, and the driver that tag belonged to when the trip was first attributed.
    driver_tag      text,
    driver_id       bigint,
    start_time      timestamptz      NOT NULL,
    end_time        timestamptz      NOT NULL,
    start_lat       double precision,
    start_lon       double precision,
    end_lat         double precision,
    end_lon         double precision,
    distance_m      int              NOT NULL,
    -- CAN (engine mileage), ODOMETER (the tracker's GPS odometer) or GPS (straight lines between fixes).
    distance_source text             NOT NULL CHECK (distance_source IN ('CAN', 'ODOMETER', 'GPS')),
    max_speed_kmh   real             NOT NULL,
    idle_s          int              NOT NULL,
    status          text             NOT NULL CHECK (status IN ('OPEN', 'CLOSED')),
    generation      bigint           NOT NULL,
    updated_at      timestamptz      NOT NULL DEFAULT now(),
    UNIQUE (device_id, start_time),
    CHECK (end_time >= start_time),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle (tenant_id, id),
    FOREIGN KEY (tenant_id, driver_id) REFERENCES driver (tenant_id, id)
);
CREATE INDEX trip_tenant_vehicle_time ON trip (tenant_id, vehicle_id, start_time DESC);
CREATE INDEX trip_tenant_tag ON trip (tenant_id, driver_tag) WHERE driver_tag IS NOT NULL;

-- ---------------------------------------------------------------------------------------------------------------
-- Events. Natural key (device_id, type, start_time).
-- ---------------------------------------------------------------------------------------------------------------
CREATE TABLE event (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       bigint      NOT NULL REFERENCES tenant (id),
    vehicle_id      bigint,
    device_id       bigint      NOT NULL REFERENCES device (id),
    driver_tag      text,
    driver_id       bigint,
    type            text        NOT NULL CHECK (type IN ('OVERSPEED', 'DEVICE_OVERSPEED', 'HARSH_ACCELERATION',
                                    'HARSH_BRAKING', 'HARSH_CORNERING', 'UNKNOWN_TAG', 'NO_DRIVER_TAG', 'POWER_UNPLUG',
                                    'OFFLINE')),
    start_time      timestamptz NOT NULL,
    -- Null while the condition lasts.
    end_time        timestamptz,
    lat             double precision,
    lon             double precision,
    payload         jsonb       NOT NULL DEFAULT '{}'::jsonb,
    -- A tracker-reported overspeed that describes the same episode as a server-detected one points at that
    -- OVERSPEED event's start_time and is left out of lists: one episode, one event.
    merged_into     timestamptz,
    acknowledged_by bigint REFERENCES app_user (id),
    acknowledged_at timestamptz,
    generation      bigint      NOT NULL,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (device_id, type, start_time),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle (tenant_id, id),
    FOREIGN KEY (tenant_id, driver_id) REFERENCES driver (tenant_id, id)
);
CREATE INDEX event_tenant_time ON event (tenant_id, start_time DESC);
CREATE INDEX event_tenant_vehicle_time ON event (tenant_id, vehicle_id, start_time DESC);
CREATE INDEX event_tenant_tag ON event (tenant_id, driver_tag) WHERE driver_tag IS NOT NULL;

-- ------------------------------------------------------------------ row-level security

ALTER TABLE trip ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON trip
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE event ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON event
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

-- ------------------------------------------------------------------ grants

-- Clients read trips and events, acknowledge events, and attribute past trips when a tag gets its driver. They
-- can change nothing else in either table.
GRANT SELECT ON trip, event TO ift_app;
GRANT UPDATE (driver_id) ON trip TO ift_app;
GRANT UPDATE (driver_id, acknowledged_by, acknowledged_at) ON event TO ift_app;
-- device_state, device_checkpoint, processing_request: deliberately no grant to ift_app.

GRANT SELECT, INSERT, UPDATE, DELETE ON
    device_state, device_checkpoint, processing_request, trip, event
    TO ift_system;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ift_app, ift_system;
