#!/bin/sh
# Writes deploy/.env for a production server: random secrets (deploy/new-env.sh) plus the production settings,
# which are left empty where only the owner knows the value. Run once per server, then edit the file.
#
#   deploy/prod/new-prod-env.sh <administrator's email> <web name> <tracker name>
#   deploy/prod/new-prod-env.sh ops@example.com app.example.com trk.example.com
#
# Keep a copy of the finished file somewhere safe and off the server (a password manager): the backups do not
# contain it, and a restored system needs the same TRACCAR_ADMIN_* values.
set -eu
cd "$(dirname "$0")/.."
[ $# -eq 3 ] || { echo "usage: $0 <administrator's email> <web name> <tracker name>" >&2; exit 2; }
./new-env.sh "$1"
cat >> .env <<ENV

# ---- Production (deploy/docker-compose.prod.yml) ----
# DNS names. Trackers are configured with IFT_TRACKER_DOMAIN, never with the numeric address.
IFT_WEB_DOMAIN=$2
IFT_TRACKER_DOMAIN=$3
IFT_ENVIRONMENT=production
# The release to run (a git tag such as v1.0.0). deploy/prod/deploy.sh sets it.
IFT_VERSION=latest

# Map tiles (decision O-5): only used when the web image is built on this server. Releases built by GitHub
# Actions take them from the repository's variables instead.
VITE_MAP_TILE_URL=
VITE_MAP_TILE_ATTRIBUTION=

# Alerts (docs/runbook.md, "Alerts"). ntfy: https://ntfy.sh/<a long random topic name>; json: a Slack-style
# incoming webhook. Empty means alerts are only logged.
IFT_ALERT_WEBHOOK_URL=
IFT_ALERT_WEBHOOK_FORMAT=ntfy
IFT_ALERT_WEBHOOK_TOKEN=

# Backups (docs/runbook.md, "Backups"). The recipient is the PUBLIC half of an age key pair (age1...); the
# private half must not be on this server. The destination is object storage at a different provider.
BACKUP_AGE_RECIPIENT=
BACKUP_REMOTE=offsite:<bucket>/intrafleettech
BACKUP_S3_PROVIDER=Other
BACKUP_S3_ENDPOINT=
BACKUP_S3_REGION=
BACKUP_S3_ACCESS_KEY_ID=
BACKUP_S3_SECRET_ACCESS_KEY=
ENV
chmod 600 .env
echo "Added the production settings to deploy/.env. Fill in the empty ones (alerts, backups) before the first start."
