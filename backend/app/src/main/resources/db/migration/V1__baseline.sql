-- Runs as ift_owner. Roles, databases and the timescaledb extension are created by
-- deploy/postgres/initdb/010-ift.sh as the superuser; fail early if that did not happen.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'timescaledb') THEN
        RAISE EXCEPTION 'timescaledb extension missing: initialise the database with deploy/postgres/initdb/010-ift.sh';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ift_app')
       OR NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ift_system') THEN
        RAISE EXCEPTION 'roles ift_app / ift_system missing: initialise the database with deploy/postgres/initdb/010-ift.sh';
    END IF;
END
$$;

-- The client (tenant) of the current transaction, set by the application with
-- set_config('app.tenant_id', <id>, true). NULL when unset, which makes every row-level security policy match nothing.
CREATE FUNCTION app_current_tenant() RETURNS bigint
    LANGUAGE sql STABLE
AS $$ SELECT NULLIF(current_setting('app.tenant_id', true), '')::bigint $$;
