#!/bin/sh
# Puts one release on this server (progress.md P6-5). Run on the server, from anywhere:
#
#   sh /opt/intrafleettech/deploy/prod/deploy.sh v1.0.0
#
# It records the version in deploy/.env, fetches that version's images, restarts what changed, and waits until
# the application answers. Trackers lose nothing while the gateway restarts: they keep their records and send
# them again until each one is acknowledged.
set -eu
cd "$(dirname "$0")/.."
[ $# -eq 1 ] || { echo "usage: $0 <version, e.g. v1.0.0>" >&2; exit 2; }
VERSION=$1
[ -f .env ] || { echo "deploy/.env is missing: run deploy/prod/new-prod-env.sh first" >&2; exit 1; }

if grep -q '^IFT_VERSION=' .env; then
    sed -i "s|^IFT_VERSION=.*|IFT_VERSION=$VERSION|" .env
else
    echo "IFT_VERSION=$VERSION" >> .env
fi

compose() { docker compose -f docker-compose.prod.yml --env-file .env "$@"; }

compose pull
compose up -d --remove-orphans

echo "Waiting for the application..."
i=0
until compose exec -T caddy wget -q -O /dev/null http://app:8080/actuator/health 2>/dev/null; do
    i=$((i + 1))
    if [ "$i" -ge 60 ]; then
        echo "The application did not answer within 5 minutes. Its last lines:" >&2
        compose logs --tail 40 app >&2
        exit 1
    fi
    sleep 5
done
compose ps
docker image prune -f > /dev/null
echo "Release $VERSION is running."
