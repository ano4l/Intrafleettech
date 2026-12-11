# Operations runbook

For whoever runs the production server (progress.md Phase 6). Commands are run on the server, in
`/opt/intrafleettech/deploy`, as a user allowed to use Docker. `dc` below stands for:

```
docker compose -f docker-compose.prod.yml --env-file .env
```

Status of this document: the stack, the backup and restore, and the alerts were rehearsed on a development machine
(progress.md Phase 6 records what was and was not run). The server set-up script and the release workflow have not
run against a real server yet; treat their first use as a test.

## What runs

| Service | What it is | Reachable from outside |
|---|---|---|
| `caddy` | HTTPS, the web app's files, `/api` passed to the application | 80, 443 |
| `app` | The application: API, ingest, trips and events, alerts | No |
| `traccar` | The tracker gateway (Teltonika protocol only) | 5027 |
| `postgres` | Both databases (`ift`, `traccar`) | No |
| `backup` | Nightly encrypted dumps, sent off the server | No |

`deploy/.env` holds every secret and setting. It is readable by root only, is not in the repository and is **not in
the backups**: keep a copy in a password manager. Without it a restore still works, but see "Restore".

## First installation

1. A server with Ubuntu 24.04, 2 cores, 4 GB. Two DNS names pointing at it: one for the web app, one for trackers.
   Trackers are configured with the name, never the number, so the server can move without visiting a truck.
2. As root: `sh setup-server.sh <address allowed to use SSH>` (from `deploy/prod/`). Also set the hosting provider's
   own firewall to the same ports: 22 from your address, 80, 443, 5027.
3. Copy the repository's `deploy/` folder to `/opt/intrafleettech/deploy`.
4. `sh prod/new-prod-env.sh <your e-mail> <web name> <tracker name>`, then fill in the empty settings in `.env`:
   alerts and backups (below).
5. `sh prod/deploy.sh <version>` (a release tag, for example `v1.0.0`). If the images are private, first
   `docker login ghcr.io` with a token that may read packages.
6. Open the web name in a browser and sign in with `IFT_ADMIN_EMAIL` and `IFT_ADMIN_PASSWORD` from `.env`; change the
   password at once.
7. Send a test alert (below), run a first backup (`dc run --rm backup now`), and set up the outside checks (below).

## Releases

A git tag `v...` builds the images and, once the repository knows the server (`.github/workflows/release.yml` lists
the settings), deploys them. By hand: `sh prod/deploy.sh <version>`. To go back, deploy the previous version; a
database migration is never undone by that, so read the release's notes first.

Restarting the gateway loses nothing: a tracker keeps each record until it is acknowledged, and the gateway
acknowledges only after storing it.

## Everyday commands

| To | Command |
|---|---|
| See what is running | `dc ps` |
| Read the application's log | `dc logs --tail 200 app` (add `-f` to follow) |
| Restart one service | `dc restart app` (or `traccar`, `caddy`) |
| Restart everything | `dc up -d --force-recreate` |
| Stop everything | `dc stop` (data stays; `dc up -d` starts it again) |
| The platform's own health | Staff sign-in, then `GET /api/v1/platform/ops/status` |
| Traccar's own screen | From your machine: `ssh -L 8082:127.0.0.1:8082 <server>`, then `http://localhost:8082`; sign in with `TRACCAR_ADMIN_*` |

Never run `dc down -v`: `-v` deletes the database.

## Alerts

The application checks itself once a minute and sends a message when a problem starts, every six hours while it
lasts, and when it ends. Messages carry counts and durations, never a client's data.

Set the channel in `.env` and restart the application (`dc up -d app`):

- A push to a phone: install the ntfy app, choose a long random topic name, set
  `IFT_ALERT_WEBHOOK_URL=https://ntfy.sh/<topic>`. Anyone who knows the topic name can read the messages, so treat
  it as a password, or use a protected topic with `IFT_ALERT_WEBHOOK_TOKEN`.
- A chat channel: set `IFT_ALERT_WEBHOOK_FORMAT=json` and the channel's incoming-webhook address.

Test it: staff sign-in, then `POST /api/v1/platform/ops/test-alert`. The answer says whether the message was accepted.

| Alert | It means | First things to check |
|---|---|---|
| No records are arriving | Trackers that were reporting with the ignition on have all been silent for 5 minutes | `dc ps`; `dc logs --tail 100 traccar`; is port 5027 reachable from outside; the SIM provider's status. With a small fleet, one truck driving out of coverage alone can cause this: raise `IFT_ALERT_MIN_EXPECTED` when the fleet is big enough |
| The gateway's forwarder is missing records | Records reached the gateway but not the application directly; reconciliation fetched them | `dc logs --tail 200 app` for refused or failed ingest; was the application restarted? Occasional after a restart is normal; continuous is not |
| Reconciliation is not running | The safety net behind the forwarder has stopped | `dc logs app` for "Reconciliation"; after a Traccar upgrade its tables may have changed |
| Trips and events are behind | Records are stored but not yet turned into trips | `dc logs app` for "Processing"; database load |
| The disk is filling up | 80% used | `df -h`; `docker system df`; old images: `docker image prune -a` |
| The backup is not working | The last run failed, or none succeeded in 26 hours | `dc logs --tail 50 backup`; the storage provider's credentials and quota |
| The HTTPS certificate needs attention | Renewal has stopped working | `dc logs caddy`; are ports 80 and 443 open; does the web name still point at this server |

**What the application cannot tell you** is that the whole server is down. Set up an outside uptime check (any
provider) on:

- `https://<web name>/healthz`, expecting 200;
- TCP port 5027 on the tracker name.

## Backups

Every night at 01:30 UTC the `backup` service dumps both databases, encrypts each dump, uploads them to object
storage at a different provider, checks the upload, and removes backups older than 30 days. The application raises
an alert if this did not happen.

Set-up, once:

1. On your own machine (not the server): `age-keygen -o intrafleettech-backup-key.txt`. Store the file in a password
   manager. It prints a public key (`age1...`): that goes into `.env` as `BACKUP_AGE_RECIPIENT`. The server can
   write backups but cannot read them; only the key file can.
2. Create a bucket at a provider other than the one that hosts the server, with an access key that may write to it.
   Fill in `BACKUP_REMOTE=offsite:<bucket>/intrafleettech` and the `BACKUP_S3_*` settings.
3. Switch on the hosting provider's own automatic server backups as well.
4. `dc up -d backup`, then `dc run --rm backup now` and `dc run --rm backup list`.

## Restore

A restore goes into **empty** databases on a server that runs the same database image as the backup was made with.

1. Prepare the server as in "First installation", steps 1 to 4, using the saved copy of `.env`. Do not start the
   stack.
2. Start only the database: `dc up -d postgres`.
3. Put the key file on the server for the duration of the restore, then:

   ```
   dc run --rm -v /root/intrafleettech-backup-key.txt:/key.txt:ro backup restore latest /key.txt
   ```

   It fetches the newest backup, checks its checksums, restores both databases, and prints each table's row count
   as backed up and as restored. It ends with "restore complete" or says what differs.
4. `dc up -d`. Sign in; check a vehicle's history. Delete the key file from the server.
5. Point the DNS names at the new server. Trackers reconnect by themselves and send what they stored meanwhile.

If the saved `.env` is lost: make a new one. The data restores the same way, and people sign in as before, but
the application can no longer sign in to the gateway (`TRACCAR_ADMIN_PASSWORD` no longer matches the restored
gateway account). Set that account's password in Traccar's own screen to the new value.

**Rehearse this every month** on a scratch server or any machine with Docker; `deploy/prod/docker-compose.rehearsal.yml`
runs the same stack on local ports without touching the real backups. Record the date and how long it took in
progress.md. A backup that has never been restored is not yet a backup.

## Secrets

| Secret | To change it | Effect |
|---|---|---|
| Administrator's password | In the web app | None |
| `IFT_JWT_SECRET` | New value in `.env`; `dc up -d app` | Everyone is signed out |
| `IFT_INGEST_SECRET` | New value in `.env`; `dc up -d app traccar` | A few seconds of records arrive through reconciliation instead |
| Database passwords (`IFT_*_PASSWORD`, `TRACCAR_DB_PASSWORD`, `POSTGRES_PASSWORD`) | `dc exec postgres psql -U postgres -c "ALTER ROLE <role> PASSWORD '<new>'"`, the same value in `.env`, then `dc up -d` | A short restart |
| `TRACCAR_ADMIN_PASSWORD` | Change it in Traccar's own screen, the same value in `.env`, `dc up -d app` | None |
| Alert channel, backup storage key | New value in `.env`; `dc up -d app` or `backup` | None |
| Backup key pair | New pair; new public key in `.env`; keep the old private key for as long as old backups are kept | None |

Change every secret a person knew when that person leaves.

## Clients and trackers

- **Add a client:** staff sign-in, Clients, add the client, then add its first administrator. Hand over the
  address and the password by two different channels, and ask them to change the password when they first sign in.
- **Add a tracker:** Trackers, add by the IMEI on the label, set the model, Activate, then assign it to the client
  and vehicle with the date it was fitted.
- **Replace a tracker:** Retire the old one (its history stays with the vehicle). Add, activate and assign the new
  one to the same vehicle from the date of the swap.
- **A tracker comes back from a truck:** Retire, then Reinstate: it returns to stock.

## A tracker has stopped reporting

1. Trackers, the tracker's page: when did the newest record arrive, and are records being refused? The page shows the reason for each
   refused record (a tracker that is not assigned for the dates it reports is the usual one).
2. Commands: send `getinfo`. An answer within seconds means it is connected and the problem is its GPS or its
   configuration. "Waiting" means it is not connected at all.
3. Not connected: is it one tracker or all of them? All of them is the "No records" alert above. One: the SIM
   (data balance, suspension, roaming), then power (was the vehicle's battery disconnected?), then coverage.
4. The gateway's view: `dc logs --tail 200 traccar | grep <IMEI>`. "Unknown device" means the tracker is not
   activated here.
5. When it reconnects it sends everything it stored; the trips appear by themselves.

## If personal data may have been exposed

Vehicle movements tied to a named driver are personal data. The research for this project records that breaches
must be reported to the regulator (POTRAZ) within 24 hours under Zimbabwe's Cyber and Data Protection Act; confirm
the exact duty with the legal advice of external check X-10 before go-live, and write the regulator's contact here.

1. Stop the exposure first: change the secret concerned (above), sign everyone out (`IFT_JWT_SECRET`), close the
   firewall if needed. Do not delete logs.
2. Write down, with times: what happened, which clients' data, how it was found.
3. Tell the data protection officer and the project owner at once. They decide on the report to the regulator and
   tell the affected clients.
4. Keep the server's logs (`dc logs > incident.log`) and a copy of the database as they were.
