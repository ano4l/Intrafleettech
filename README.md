# Intrafleettech

Fleet tracking as a service for client fleets in Zimbabwe. Teltonika FMC920 and FMC150 trackers report to a Traccar
gateway; the application stores every record, derives trips and events (overspeed, harsh driving, driver tags,
unplugged and silent trackers), and shows each client its own vehicles, drivers, trips and events. Clients name their
own sites (depots, customers, borders) and get arrivals and departures; reports add a period up by day, vehicle,
driver and site, with CSV files, a PDF of the whole report and an optional AI-written summary. Clients never see
each other's data.

`docs/app-guide.md` explains the whole application: how each part works and why, how it scales, what is planned,
and what to know before changing it. The phased plan, decisions and results are in `progress.md` (kept next to this
repository's folder). The user interface started from the Fourth Pillar design; its visual language is described in
`frontend.md`.

## What is in this repository

- `backend/` — Java 21, Spring Boot. Modules: `codec` (Teltonika Codec 8 / 8 Extended), `simulator` (simulated
  trackers and driving scenarios), `app` (API, ingest, processing).
- `frontend/` — React and TypeScript, built with Vite. Live map, trips, drivers, events, alerts, sites, reports, and the
  staff screens for clients and trackers.
- `deploy/` — the development stack (PostgreSQL with TimescaleDB, Traccar) and the scripts that create its secrets
  and demonstration data.
- `deploy/docker-compose.prod.yml`, `deploy/Caddyfile`, `deploy/backup/`, `deploy/prod/` — the production stack: HTTPS
  proxy, nightly encrypted backups with a tested restore, server set-up and release scripts. `docs/runbook.md` is
  the operations manual; `.github/workflows/` builds, tests and releases.
- `deploy/bench/` and `docs/` — for the bench session with real trackers: the runbook (`docs/bench-runbook.md`), the
  draft configuration profile, the vehicle support table, and a script that compares our decoding with flespi's.

## Run it locally

You need Docker, Java 21 with Maven, Node 20.19 or newer, and Python 3 for the demonstration data.

1. Create the secrets file and start the database and the tracker gateway:

   ```powershell
   deploy/new-env.ps1 -AdminEmail admin@example.test
   docker compose -f deploy/docker-compose.dev.yml --env-file deploy/.env up -d
   ```

   `deploy/.env` holds the first administrator's password (`IFT_ADMIN_PASSWORD`). If port 5432 is taken, add
   `IFT_PG_PORT=5433` to the file before starting.

2. Build and start the application. It reads its settings from the environment; load `deploy/.env` into the shell
   first:

   ```powershell
   Get-Content deploy/.env | ForEach-Object { $name, $value = $_ -split '=', 2; Set-Item "env:$name" $value }
   Set-Location backend
   mvn -q package -DskipTests
   java -jar app/target/app-0.1.0-SNAPSHOT.jar
   ```

   If the database or the application is not on its default port, also set `IFT_DB_URL`, `TRACCAR_DB_URL`
   (`jdbc:postgresql://localhost:<port>/ift` and `/traccar`) and `PORT`, and point `TRACCAR_FORWARD_URL` in
   `deploy/.env` at the application's port.

3. Start the user interface:

   ```powershell
   Set-Location frontend
   npm ci
   npm run dev
   ```

   Vite serves it on `http://localhost:5173` and passes `/api` on to `http://localhost:8080`. For another backend
   address put `VITE_DEV_API=http://localhost:<port>` in `frontend/.env.development.local`.

4. Optional: create two demonstration clients and drive their trucks with the simulator.

   ```powershell
   python deploy/seed-demo.py
   ```

   The script prints one simulator command per truck and writes the demonstration sign-ins to `deploy/.env.demo`.
   Development only.

## Verify

```powershell
Set-Location backend
mvn verify

Set-Location ../frontend
npm run build
```

`mvn verify` starts PostgreSQL and Traccar in containers (Testcontainers), so Docker must be running.

### Browser tests

The built frontend in a real browser (Playwright) against a throwaway copy of the whole stack: its own database,
Traccar and application in containers, under its own project name and ports, with its own generated sign-ins. It
never touches the development stack or `deploy/.env`.

```powershell
Set-Location frontend
npx playwright install chromium   # once
npm run e2e:up                    # builds and starts the stack, adds the two demonstration clients
npm run e2e                       # builds the frontend, serves it and runs the tests
npm run e2e:down                  # removes the stack and its data
```

`e2e/smoke.spec.ts` is the client side (sign-in, the fleet loads, another client's vehicle is "not found");
`e2e/staff.spec.ts` walks through setting a client up: client, vehicle, user, rules, a tracker from stock onto the
vehicle, a command, retiring it, and the new administrator archiving the vehicle and changing their password. Set
`IFT_E2E_SHOTS` to a folder to keep a picture of each screen on the way. The stack uses ports 8091 (API), 5439,
5037 and 8092, and the tests serve the frontend on 4174; move them with `IFT_E2E_APP_PORT`, `IFT_E2E_PG_PORT`,
`IFT_E2E_TRACKER_PORT`, `IFT_E2E_TRACCAR_PORT` and `IFT_E2E_WEB_PORT` before `e2e:up`. CI runs the same three commands (job `browser`).

## Frontend settings

| Variable | Purpose |
|---|---|
| `VITE_API_BASE_URL` | Where the API is when it is not on the page's own origin. Empty means the same origin. |
| `VITE_MAP_TILE_URL` | Map tile URL template of the contracted provider. |
| `VITE_MAP_TILE_ATTRIBUTION` | The attribution the provider requires. |

Without `VITE_MAP_TILE_URL` the map uses the public OpenStreetMap tile servers. That is acceptable for development
only: production needs a contracted tile provider or self-hosted tiles (decision O-5 in `progress.md`).

The root `vercel.json` builds the frontend from `frontend/` as a static site. A static deployment must set
`VITE_API_BASE_URL`, and the backend's `FRONTEND_ORIGIN` must name the site's origin.
