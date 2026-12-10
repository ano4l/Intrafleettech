#!/bin/bash
# Creates the roles and databases for Intrafleettech. Runs once, as the Postgres superuser, on an empty data
# directory (docker-entrypoint-initdb.d). The same script is used by the dev stack and by integration tests.
#
# Roles:
#   ift_owner           owns database "ift"; used only by Flyway migrations
#   ift_app             tenant-scoped API access; subject to row-level security; owns nothing
#   ift_system          ingest, processing and platform-staff access; BYPASSRLS
#   traccar             owns database "traccar"; used only by Traccar
#   ift_traccar_reader  read-only access to Traccar's tables, for the reconciliation tailer
set -euo pipefail

: "${IFT_OWNER_PASSWORD:?IFT_OWNER_PASSWORD is required}"
: "${IFT_APP_PASSWORD:?IFT_APP_PASSWORD is required}"
: "${IFT_SYSTEM_PASSWORD:?IFT_SYSTEM_PASSWORD is required}"
: "${TRACCAR_DB_PASSWORD:?TRACCAR_DB_PASSWORD is required}"
: "${IFT_TRACCAR_READER_PASSWORD:?IFT_TRACCAR_READER_PASSWORD is required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    -v owner_pw="$IFT_OWNER_PASSWORD" \
    -v app_pw="$IFT_APP_PASSWORD" \
    -v system_pw="$IFT_SYSTEM_PASSWORD" \
    -v traccar_pw="$TRACCAR_DB_PASSWORD" \
    -v reader_pw="$IFT_TRACCAR_READER_PASSWORD" <<'EOSQL'
CREATE ROLE ift_owner LOGIN PASSWORD :'owner_pw';
CREATE ROLE ift_app LOGIN NOBYPASSRLS PASSWORD :'app_pw';
CREATE ROLE ift_system LOGIN BYPASSRLS PASSWORD :'system_pw';
CREATE ROLE traccar LOGIN PASSWORD :'traccar_pw';
CREATE ROLE ift_traccar_reader LOGIN PASSWORD :'reader_pw';

CREATE DATABASE ift OWNER ift_owner;
-- Traccar (6.8+) installs TimescaleDB itself when available and makes tc_positions a hypertable; see
-- DataSourceConfig.traccarDataSource for the one setting our reader has to change because of that.
CREATE DATABASE traccar OWNER traccar;
REVOKE ALL ON DATABASE ift FROM PUBLIC;
REVOKE ALL ON DATABASE traccar FROM PUBLIC;
GRANT CONNECT ON DATABASE ift TO ift_owner, ift_app, ift_system;
GRANT CONNECT ON DATABASE traccar TO traccar, ift_traccar_reader;

\connect ift
CREATE EXTENSION IF NOT EXISTS timescaledb;
-- Note: TimescaleDB chunk tables (schema _timescaledb_internal) copy their hypertable's grants but not its
-- row-level security. The schema itself must stay usable (TimescaleDB needs it on every query), so hypertables are
-- never granted to ift_app; clients read them through tenant-filtered views (see V3__telemetry.sql).
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO ift_owner;
GRANT USAGE ON SCHEMA public TO ift_app, ift_system;

\connect traccar
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO traccar;
GRANT USAGE ON SCHEMA public TO ift_traccar_reader;
-- Traccar creates its tables on first start; make every table it creates readable by the tailer.
ALTER DEFAULT PRIVILEGES FOR ROLE traccar IN SCHEMA public GRANT SELECT ON TABLES TO ift_traccar_reader;
EOSQL
