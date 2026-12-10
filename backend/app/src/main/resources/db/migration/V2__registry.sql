-- Registry: clients (tenants), users, vehicles, drivers, driver tags, trackers (devices) and their assignment history.
--
-- Tenant isolation rule (progress.md, rule 8): every table holding client data has tenant_id and a row-level
-- security policy. The API role ift_app is never a table owner and has NOBYPASSRLS, so policies always apply to it.
-- Tables the API role must never touch get no grant to ift_app at all.

CREATE TABLE tenant (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name       text        NOT NULL CHECK (length(btrim(name)) > 0),
    status     text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    internal   boolean     NOT NULL DEFAULT false,
    settings   jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL DEFAULT now()
);
-- Exactly one internal tenant holds stock and bench trackers.
CREATE UNIQUE INDEX tenant_single_internal ON tenant (internal) WHERE internal;
INSERT INTO tenant (name, internal) VALUES ('Intrafleettech stock', true);

CREATE TABLE app_user (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id     bigint REFERENCES tenant (id),
    email         text        NOT NULL CHECK (position('@' IN email) > 1),
    display_name  text        NOT NULL,
    password_hash text        NOT NULL,
    role          text        NOT NULL CHECK (role IN ('PLATFORM_ADMIN', 'TENANT_ADMIN', 'DISPATCHER', 'VIEWER')),
    status        text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DISABLED')),
    failed_logins int         NOT NULL DEFAULT 0,
    locked_until  timestamptz,
    last_login_at timestamptz,
    created_at    timestamptz NOT NULL DEFAULT now(),
    -- Platform staff belong to no tenant; everyone else belongs to exactly one.
    CHECK ((role = 'PLATFORM_ADMIN') = (tenant_id IS NULL))
);
CREATE UNIQUE INDEX app_user_email ON app_user (lower(email));
CREATE INDEX app_user_tenant ON app_user (tenant_id);

-- Refresh tokens are read and written only by the login service (system role).
CREATE TABLE refresh_token (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    bigint      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    family_id  uuid        NOT NULL,
    token_hash bytea       NOT NULL UNIQUE,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX refresh_token_family ON refresh_token (family_id);
CREATE INDEX refresh_token_user ON refresh_token (user_id);

CREATE TABLE vehicle (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id           bigint      NOT NULL REFERENCES tenant (id),
    reg_no              text        NOT NULL CHECK (length(btrim(reg_no)) > 0),
    name                text,
    make                text,
    model               text,
    year                int CHECK (year BETWEEN 1950 AND 2100),
    speed_limit_kmh     int CHECK (speed_limit_kmh BETWEEN 10 AND 200),
    requires_driver_tag boolean     NOT NULL DEFAULT false,
    settings            jsonb       NOT NULL DEFAULT '{}'::jsonb,
    archived_at         timestamptz,
    created_at          timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id)
);
CREATE UNIQUE INDEX vehicle_reg_no ON vehicle (tenant_id, upper(reg_no)) WHERE archived_at IS NULL;

CREATE TABLE driver (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   bigint      NOT NULL REFERENCES tenant (id),
    name        text        NOT NULL CHECK (length(btrim(name)) > 0),
    phone       text,
    licence_no  text,
    archived_at timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id)
);
CREATE INDEX driver_tenant ON driver (tenant_id);

-- A physical driver tag (iButton key or 1-Wire card), identified by 16 upper-case hex characters.
-- Unknown tags seen by a tracker are created here with no driver.
CREATE TABLE driver_tag (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  bigint      NOT NULL REFERENCES tenant (id),
    tag_id     text        NOT NULL CHECK (tag_id ~ '^[0-9A-F]{16}$'),
    driver_id  bigint,
    first_seen timestamptz,
    last_seen  timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, tag_id),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, driver_id) REFERENCES driver (tenant_id, id)
);

-- A tracker. Created only by platform staff; starts in the internal tenant as STOCK.
CREATE TABLE device (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    imei              text        NOT NULL UNIQUE CHECK (imei ~ '^[0-9]{15}$'),
    model             text        NOT NULL CHECK (model IN ('FMC150', 'FMC920')),
    tenant_id         bigint      NOT NULL REFERENCES tenant (id),
    vehicle_id        bigint,
    sim_iccid         text,
    sim_msisdn        text,
    status            text        NOT NULL DEFAULT 'STOCK' CHECK (status IN ('STOCK', 'ACTIVE', 'RETIRED')),
    traccar_device_id bigint,
    config_profile    text,
    last_seen         timestamptz,
    created_at        timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, id),
    -- A device can only be fitted to a vehicle of its own tenant.
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle (tenant_id, id)
);
CREATE UNIQUE INDEX device_one_per_vehicle ON device (vehicle_id) WHERE vehicle_id IS NOT NULL AND status <> 'RETIRED';
CREATE INDEX device_tenant ON device (tenant_id);

-- Which tenant and vehicle a tracker belonged to, over time. Ingest stamps each record with the tenant whose
-- assignment covers the record's device time, so a backlog uploaded after a reassignment keeps the old tenant.
CREATE TABLE device_assignment (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    device_id  bigint      NOT NULL REFERENCES device (id),
    tenant_id  bigint      NOT NULL REFERENCES tenant (id),
    vehicle_id bigint,
    valid_from timestamptz NOT NULL,
    valid_to   timestamptz,
    created_by bigint REFERENCES app_user (id),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (valid_to IS NULL OR valid_to > valid_from),
    FOREIGN KEY (tenant_id, vehicle_id) REFERENCES vehicle (tenant_id, id)
);
CREATE UNIQUE INDEX device_assignment_open ON device_assignment (device_id) WHERE valid_to IS NULL;
CREATE INDEX device_assignment_device ON device_assignment (device_id, valid_from);
CREATE INDEX device_assignment_tenant ON device_assignment (tenant_id);

-- ------------------------------------------------------------------ row-level security

ALTER TABLE tenant ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON tenant
    USING (id = app_current_tenant());

ALTER TABLE app_user ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app_user
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE vehicle ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON vehicle
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE driver ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON driver
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE driver_tag ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON driver_tag
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE device ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON device
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

ALTER TABLE device_assignment ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON device_assignment
    USING (tenant_id = app_current_tenant()) WITH CHECK (tenant_id = app_current_tenant());

-- ------------------------------------------------------------------ grants

GRANT SELECT ON tenant, device, device_assignment TO ift_app;
GRANT SELECT, INSERT, UPDATE ON app_user, vehicle, driver, driver_tag TO ift_app;
-- refresh_token: deliberately no grant to ift_app.

GRANT SELECT, INSERT, UPDATE, DELETE ON
    tenant, app_user, refresh_token, vehicle, driver, driver_tag, device, device_assignment
    TO ift_system;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ift_app, ift_system;
