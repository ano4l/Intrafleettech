#!/bin/sh
# Writes deploy/.env with random secrets. Usage: deploy/new-env.sh admin@your-domain
# Refuses to replace an existing file: its passwords are already inside the database volume.
set -eu
cd "$(dirname "$0")"
[ $# -eq 1 ] || { echo "usage: $0 <platform administrator's email>" >&2; exit 2; }
[ ! -e .env ] || { echo "deploy/.env already exists; not replacing it" >&2; exit 1; }
secret() { openssl rand -hex "$1"; }
umask 077
cat > .env <<ENV
POSTGRES_PASSWORD=$(secret 24)
IFT_OWNER_PASSWORD=$(secret 24)
IFT_APP_PASSWORD=$(secret 24)
IFT_SYSTEM_PASSWORD=$(secret 24)
TRACCAR_DB_PASSWORD=$(secret 24)
IFT_TRACCAR_READER_PASSWORD=$(secret 24)
IFT_INGEST_SECRET=$(secret 32)
IFT_JWT_SECRET=$(secret 48)
IFT_ADMIN_EMAIL=$1
IFT_ADMIN_PASSWORD=$(secret 12)
TRACCAR_ADMIN_EMAIL=gateway@intrafleettech.invalid
TRACCAR_ADMIN_PASSWORD=$(secret 24)
ENV
echo "Wrote deploy/.env. The first administrator's password is in it (IFT_ADMIN_PASSWORD); change it after the first login."
