# Intrafleettech: the application explained

| | |
|---|---|
| Written | 2026-12-13 |
| Describes | The code on branch `feature/staff-screens-smoke-test` (commit `6792433`), open as pull request 1 against `main` |
| Repository | `github.com/ano4l/Intrafleettech` (public). On the development machine the checkout's folder is still called `FourthPillar/` |
| Companion files | In this folder: `runbook.md`, `bench-runbook.md`, `device-profiles/`, `vehicle-support.md`. Kept next to the repository's folder and not in it: `progress.md` (the plan and its results, the source of truth), `reports/` and `research_notes/` (the research), `samples/` (two sample PDF reports) |

This file explains the whole application to someone who has not seen it: what it is for, how every part works, why it was built that way, how far it can grow and what has to change when it does, what is planned next, and what an agent must know before touching the code.

It is a guide, not the plan. Where this file and `progress.md` disagree, `progress.md` wins, and this file should be corrected. It is in the repository so that anyone who clones the code has it; the plan and the research it refers to are not, and paths to them below are marked as outside the repository.

**How to read it.** Sections 1 to 3 are the short version. Sections 4 to 12 walk through the system part by part. Section 13 is about growth. Section 14 is the future plan. Section 15 is for agents and is the one to read before changing anything.

**How certain each statement is.** The project marks facts as confirmed, reported, estimated or still to be verified. This guide keeps that habit in plain words: it says "measured" only for something measured, "tested" only for something a test proves, and "not verified" where nobody has checked. Nothing in this application has yet met a real tracker, a real server or a real client. Everything was built and tested against a simulated tracker, real PostgreSQL and real Traccar in containers.

---

## Contents

1. [What the product is](#1-what-the-product-is)
2. [Where the project stands](#2-where-the-project-stands)
3. [The system in one picture](#3-the-system-in-one-picture)
4. [The repository](#4-the-repository)
5. [The life of one record](#5-the-life-of-one-record)
6. [The database](#6-the-database)
7. [Clients kept apart, and security](#7-clients-kept-apart-and-security)
8. [Ingest in detail](#8-ingest-in-detail)
9. [The processing engine](#9-the-processing-engine)
10. [What users can do: features and API](#10-what-users-can-do-features-and-api)
11. [The frontend](#11-the-frontend)
12. [Running it: development, production, tests](#12-running-it-development-production-tests)
13. [Built for scale](#13-built-for-scale)
14. [The future plan](#14-the-future-plan)
15. [What agents must know](#15-what-agents-must-know)
16. [Glossary](#16-glossary)
17. [Where to find things](#17-where-to-find-things)

---

## 1. What the product is

### 1.1 The business

Intrafleettech is a fleet tracking service for a company based in Zimbabwe. The company fits its own Teltonika trackers to client trucks and sells tracking to those clients as a service. Each client signs in and sees only its own vehicles. Intrafleettech's own staff see all clients and manage the trackers.

So there are two kinds of user:

- **Client users**, who belong to one client (a "tenant" in the code). Three roles: administrator (`TENANT_ADMIN`), dispatcher (`DISPATCHER`) and viewer (`VIEWER`).
- **Platform staff** (`PLATFORM_ADMIN`), who belong to no client. They create clients, hold the tracker stock, assign trackers to vehicles, send commands to trackers and watch the platform's health.

### 1.2 Requirements confirmed by the owner (2026-12-09)

| Requirement | Detail |
|---|---|
| Business model | Tracking as a service for several client fleets |
| Pilot size | Under 20 vehicles |
| Hardware | Teltonika FMC920 and FMC150 only |
| Pilot data | Location and trips; engine data from the truck's CAN bus; driver tags; overspeeding |
| Hosting | Anywhere, preferably Africa; leanest cost that is still dependable |
| Region | Trucks operate in Zimbabwe; some may cross borders |

The client's formal scope of work had not arrived when this was written. When it does, it must be reconciled with the plan (external check X-13).

### 1.3 The two tracker models

| | FMC920 | FMC150 |
|---|---|---|
| Location, trips, overspeed | Yes | Yes |
| Engine data from the CAN bus | No | Yes |
| Wired driver tag reader | No | Yes |
| Use it where | Location is enough | Engine data or driver tags are wanted |

Both report over TCP using Teltonika's Codec 8 Extended. The order code for both is `-QJIB0`.

### 1.4 What a client gets today

- A live map of its vehicles with status (moving, idling, parked, offline, no GPS), speed, driver and last position, updating without a reload.
- Trip history with the path on the map, distance, duration, idle time, maximum speed, driver, and the start and end place by name when they fall inside one of the client's sites.
- Events: overspeed (by the server's per-vehicle limit and by the tracker's own limit), harsh acceleration, braking and cornering, unknown driver tag, trip without a tag, tracker unplugged from power, tracker gone silent. Events can be acknowledged.
- Drivers and their tags, with trips attributed to the driver whose tag was presented.
- Engine readings where the truck delivers them: mileage, engine hours, fuel level, fuel used, fuel rate, engine speed, coolant temperature, supply voltage.
- Sites (geofences): circles or outlines drawn on the map, with arrivals, departures and "who is there now".
- Alerts inside the application: a bell with an unread count and an Alerts page, driven by rules each client sets.
- Reports for any period up to a year: totals with the change on the period before, per day, per vehicle, per driver, per site, the ten worst overspeeds; CSV files, a PDF of the whole report, and an optional AI-written summary that is off by default.
- User management for the client's administrator, and a dialog for every user to change their own password.

### 1.5 What is deliberately not built

- Maintenance planning, a fuel desk, analytics and an AI assistant. They appear in the navigation as disabled "not in pilot" items.
- Remote immobilisation. The command screen can only send a short list of harmless commands, and nothing that switches an output.
- Billing and client self-signup.
- Sending anything out of the application by email, SMS or push. Alerts and reports exist only inside the application so far.
- Street addresses for positions (that needs a paid geocoding service).

---

## 2. Where the project stands

### 2.1 Phases

| Phase | What | State on 2026-12-13 |
|---|---|---|
| R | Research | Done |
| 0 | Project setup | Done in practice; two small paper items left (a note in the plan, a wiki check a person must do) |
| 1 | Clients, sign-in, registry | Done |
| 2 | Ingest path | Done; zero loss and zero duplicates in every failure test |
| 2A | Security and reliability audit of phases 1 and 2 | Done |
| 3 | Processing engine (trips, events, drivers, engine data) | Done |
| 4 | API, live stream, frontend | Done; staff screens walked through in a browser on 2026-12-13 |
| 5 | Real trackers on the bench | Waiting for hardware; every tool that needs no tracker is built |
| 6 | Production environment | Waiting for a server; the whole stack is built and was rehearsed on a development machine |
| 7 | Pilot rollout | Not started; needs 4, 5 and 6 |
| 8 | After the pilot | Partly built ahead: sites, reports, PDF, alerts, optional AI summary |

The owner's standing instruction is to build everything that needs no hardware, hosting or final scope before those arrive. That is why parts of phases 5, 6 and 8 exist before phase 7 has begun.

### 2.2 Git state

- `main` is at `35746f5` (in-app alerts).
- Pull request 1 (`feature/staff-screens-smoke-test`) adds two commits: `fa97695` (the PDF report) and `6792433` (browser tests, three screens, clearer validation messages). All three CI jobs passed on it. It was not merged when this was written.
- Older remote `fourthpillar-base` is the original design codebase, kept read-only. Never push to it.

### 2.3 What has been verified, and what has not

Verified by automated tests against real PostgreSQL with TimescaleDB and real Traccar 6.18.1 in containers:

- 289 backend tests (codec 21, simulator 56, application 212 with one deliberate skip).
- 10 browser tests of the built frontend against a whole throwaway stack.
- A 50-tracker, 24-hour soak: 133,469 records, every one stored exactly once, with processing running beside the upload.

Verified by a person or agent looking at it in a browser: the client screens at desktop and phone width, the staff screens at desktop width, the three newest screens at phone width.

Rehearsed on a development machine only: the production stack behind Caddy, backup and restore of both databases, the "no records are arriving" alert.

**Not verified anywhere:**

- Anything on a real FMC150 or FMC920: the meaning and units of every reading, the driver tag's byte order, command replies, data use, how the tracker behaves after a coverage gap.
- Anything on a real server: certificate issuance, the firewall script, the release workflow, upload to real object storage, memory under load.
- The AI summary against the real provider.
- The staff screens while a tracker is actually sending.

---

## 3. The system in one picture

```
 Trucks (FMC150 / FMC920, mobile data SIM)
        |  TCP 5027, Codec 8 Extended, IMEI handshake, 4-byte acknowledgement
        v
 +--------------------+         +----------------------------------------------+
 | Traccar (headless) |         | Spring Boot application (one process)        |
 |  decodes, acks     |--HTTP-->| ingest: adapter -> canonical record          |
 |  database: traccar | forward |   -> idempotent sink (position hypertable)   |
 +--------------------+         | reconcile: tails traccar.tc_positions        |
        ^    |                  | processing: status, trips, overspeed,        |
        |    +---SQL read------>|   drivers, engine data, site visits          |
        |  REST: register       | reports rollup, alert dispatcher, ops watch  |
        |  trackers, commands   | api: /api/v1/... per client                  |
        +-----------------------| stream: Server-Sent Events                   |
                                +----------------------------------------------+
                                          |                  ^
                                          v                  | HTTPS (Caddy)
                                PostgreSQL 17 + TimescaleDB  |
                                database: ift                |
                                (row-level security)         |
                                               React frontend (static files)
```

### 3.1 The services

| Service | What it is | Reachable from outside |
|---|---|---|
| `caddy` | HTTPS proxy that also serves the built frontend | Ports 80 and 443 |
| `app` | The Spring Boot application | No; Caddy passes `/api` to it |
| `traccar` | Open-source tracker gateway, version 6.18.1, used without its own screens | Port 5027 for trackers; its web screen only on the server's loopback address |
| `postgres` | PostgreSQL 17 with TimescaleDB 2.32.2, two databases: `ift` (the product) and `traccar` (the gateway) | No |
| `backup` | Nightly encrypted dumps of both databases to object storage | No |

One server runs all five at pilot size.

### 3.2 The sixteen architecture decisions

These are settled. Do not reopen one without the owner's say-so.

| # | Decision | Why |
|---|---|---|
| D1 | Traccar 6.18.1, self-hosted and headless, is the tracker gateway for the pilot | It already decodes the Teltonika protocol, sends acknowledgements and handles commands. First truck live in days rather than weeks |
| D2 | One internal telemetry format, the canonical record, sits between any gateway and the rest | The gateway can change, or a new tracker model can arrive, without touching the product |
| D3 | Two feeders, one idempotent sink: Traccar pushes each position over HTTP, and a job tails Traccar's database | The push alone loses data when the application is down; the tail alone is slow. Both call the same insert, which ignores duplicates |
| D4 | PostgreSQL 17 with TimescaleDB, one instance, two databases | Volumes are small; TimescaleDB Community is free to self-host |
| D5 | One shared schema; `tenant_id` on every client table, enforced in code and by PostgreSQL row-level security | Lowest operating effort; the database refuses cross-client reads even when code forgets a filter |
| D6 | A record's client comes only from our own registry (IMEI to client). Unknown IMEIs are refused | The protocol has no authentication beyond the IMEI |
| D7 | Sign-in inside the application with self-issued signed tokens; no separate identity server | Costs nothing and adds no service |
| D8 | Live updates by Server-Sent Events from one application instance; no message broker | Live tracking is one-way; a broker is needed only when a second instance runs |
| D9 | A modular monolith plus two small modules: `codec` and `simulator` | The simulator lets all software be built before hardware arrives; the codec is the core of a future own gateway |
| D10 | Trips, overspeed, drivers and engine data are derived in our backend, not in Traccar | They must know about clients, be configurable per vehicle, and survive a gateway change |
| D11 | Overspeed is detected twice: on the tracker (one hard limit) and on the server (per-vehicle limits) | The tracker supports only one threshold |
| D12 | FMC150 where engine data or tags are needed, FMC920 elsewhere; all on TCP and Codec 8 Extended | The FMC920 has no CAN connection or tag port; plain Codec 8 drops readings numbered above 255 |
| D13 | Pilot hosting: one 2-core, 4 GB server in Johannesburg, Docker Compose, Caddy | About 17 to 25 ms from Harare; roughly US$24 a month (estimate, price not confirmed) |
| D14 | The API prefix is `/api/v1` | Matches the backend |
| D15 | Times are stored in UTC and shown in Central Africa Time (Africa/Harare, UTC+2) | |
| D16 | Whether to write an own gateway is decided at the end of the pilot | Traccar's weaknesses are acceptable for a pilot, and are worked around |

---

## 4. The repository

```
Intrafleettech/                      the working folder on the development machine; not a git repository
  progress.md                        the plan and results (source of truth); outside the repository
  reports/, research_notes/          the research behind the decisions; outside the repository
  samples/                           two sample PDF reports; outside the repository
  FourthPillar/                      the git repository (the folder kept its old name)
    backend/
      pom.xml                        Maven parent: Spring Boot 3.5.4, Java 21
      codec/                         Teltonika codec, pure Java, no Spring
      simulator/                     a fake tracker for the command line
      app/                           the Spring Boot application
    frontend/                        React 19, TypeScript, Vite
      src/                           the application
      e2e/                           Playwright browser tests and their stack script
    deploy/                          compose files, Caddy, backup image, scripts
    docs/                            this guide, operations runbook, bench runbook, device profiles
    .github/workflows/               ci.yml and release.yml
    frontend.md                      the original visual design notes
```

### 4.1 Backend module `codec`

Pure Java with no dependencies on Spring. It encodes and decodes the Teltonika wire protocol: `Crc16`, `Imei` (handshake and check digit), `AvlCodec`, `AvlPacket`, `AvlRecord`, `IoElement` (Codec 8 and 8 Extended), `Codec12` (commands), `Frames` and `TeltonikaStreamDecoder` (a decoder that tolerates split and merged network reads). The application does not use it to receive data today, because Traccar does the receiving. It exists for the simulator and as the heart of an own gateway if one is ever written.

### 4.2 Backend module `simulator`

A command-line program that behaves like a tracker: it opens a TCP connection, sends its IMEI, waits for acceptance, sends packets, checks the 4-byte acknowledgement and resends when it is wrong. It can drive five Zimbabwean corridors (Harare to Beitbridge, Mutare, Chirundu and Bulawayo; Bulawayo to Victoria Falls), as either model, and play nine scenarios: `NORMAL`, `IGNITION_CYCLES`, `OVERSPEED`, `DRIVER_TAGS`, `NO_FIX`, `FUTURE_TIMESTAMP`, `DUPLICATES`, `HARSH_DRIVING`, `POWER_UNPLUG`. It can also go offline and flush a backlog, oldest first.

```
java -jar backend/simulator/target/simulator-0.1.0-SNAPSHOT-all.jar --help
```

The routes follow the real roads: each is the road geometry from OpenStreetMap (© OpenStreetMap contributors, ODbL), thinned to stay within 4 m of the road, 700 to 1,300 points a route. `--route` also takes any GeoJSON file with a LineString, for a corridor that is not bundled.

### 4.3 Backend module `app`, package by package

All under `com.intrafleettech`.

| Package | What it holds |
|---|---|
| `config` | `DataSourceConfig` (the three connection pools and the `TenantDb`, `SystemDb`, `TraccarDb` wrappers), `IftProperties` (settings), `WebConfig`, `BodyLimitFilter` (request size limits) |
| `tenancy` | `TenantContext` and `TenantTransactionManager`, which tell the database which client a transaction belongs to |
| `auth` | `AuthController`, `AuthService`, `TokenService`, `SecurityConfig`, `LoginRateLimiter`, `BoundedPasswordEncoder` (caps concurrent password hashing), `BootstrapAdmin` (creates the first staff account), `CurrentUser`, `Role` |
| `api` | `ApiException` and `ApiExceptionHandler`: every error leaves the API as a problem-details answer with a plain message |
| `registry` | Client-side registry endpoints: `VehicleController`, `DriverController`, `TagController`, `UserController`, `TenantDeviceController` (read-only view of the client's trackers) |
| `platform` | Staff endpoints: `PlatformTenantController`, `PlatformDeviceController`, `PlatformSetupController`, `PlatformCommandController`, `PlatformBenchController`, `PlatformOpsController`, `PlatformReportingController` |
| `gateway` | `TraccarClient` (Traccar's REST API) and `TraccarSync` (keeps Traccar's device list equal to ours) |
| `ingest` | `TelemetryRecord` (the canonical record), `AvlDictionary`, `TraccarPositionAdapter`, `AvlRecordAdapter`, `TraccarForwardController` (feeder A), `ReconciliationTailer` (feeder B), `TelemetrySink` |
| `processing` | `Engine` (the pure fold), `EngineState`, `Pos`, `Outputs`, `Settings`, `TenantSettings`, `Zone` (site shapes), `DeviceProcessor` (one run for one tracker), `ProcessingScheduler`, `OfflineCheck` |
| `fleet` | What clients read: `FleetController`, `PositionController`, `TripController`, `FleetTripController`, `EventController`, `EngineDataController`, `LiveStreamController` |
| `geofence` | `GeofenceController` and `Places` (names a point by the smallest site containing it) |
| `reports` | `Reports`, `ReportController`, `ReportRollup`, `ReportRollupJob`, `ReportPdf`, `ReportInsights`, `AiProperties` |
| `notify` | Alerts for clients: `NotificationDispatcher`, `NotificationJob`, `NotificationController`, `NotifyProperties` |
| `commands` | Commands to trackers: `CommandService`, `CommandPolicy`, `CommandDispatcher` |
| `ops` | The platform watching itself: `HealthChecks`, `HealthSnapshot`, `AlertRules`, `AlertService`, `AlertNotifier`, `CertificateCheck`, `OpsWatch`, `AlertProperties` |

Database migrations are in `app/src/main/resources/db/migration/`, `V1` to `V9`.

Note that the layout differs from the one first planned: there is no `telemetry` or `stream` package. Position reads and the stream are in `fleet`.

### 4.4 Technology choices that differ from a typical Spring application

- **No JPA or Hibernate.** Every query is explicit SQL through Spring's `JdbcClient`. Explicit SQL suits row-level security and hypertables, and every query names its client filter in plain sight.
- **Virtual threads are on.** Request handling and the live stream each use a virtual thread, so a long-lived stream costs no pooled thread.
- **Three connection pools:** `ift-tenant` (role `ift_app`, 10 connections), `ift-system` (role `ift_system`, 12 connections), `traccar-reader` (2 connections, read-only on Traccar's database).
- **Flyway runs as a fourth role**, `ift_owner`, which the running application never uses for anything else.

### 4.5 Frontend

React 19.2.8, TypeScript 7.0.2, Vite 8.2.1, Leaflet 1.9.4, lucide-react for icons. Every dependency is an exact version. There is no router library and no state library.

| Path | What it holds |
|---|---|
| `src/api/client.ts` | The API client: sign-in, token refresh, the stream reader, password change |
| `src/api/types.ts` | Response types |
| `src/app/App.tsx` | Session gate and path-based routing |
| `src/app/state.tsx` | Hooks: session, `useLoad`, `useAction`, and the live fleet kept current by the stream |
| `src/components/` | `Shell` (navigation, header, operator block), `MapView`, `SiteMap`, `AlertsMenu` (the bell), `ControlCenter`, `ModulePrimitives` (page header, panels, tables, `Field`, `Dialog`, notices) |
| `src/features/` | One folder per screen: `auth`, `dashboard`, `fleet`, `vehicle`, `trips`, `drivers`, `events`, `alerts`, `sites`, `reports`, `users`, and `platform` (staff: `Clients`, `Devices`, `TrackerTools`) |
| `src/lib/format.ts` | Central Africa Time, distances, speeds, labels for statuses and events |
| `src/styles.css`, `src/app.css` | The base design, and what was added for these screens |
| `e2e/` | `stack.mjs`, `support.ts`, `smoke.spec.ts`, `staff.spec.ts` |

---

## 5. The life of one record

Following one position from the truck to the screen is the quickest way to understand the system.

### 5.1 On the wire

1. The tracker opens a TCP connection to port 5027 and sends two bytes of length followed by its 15-digit IMEI.
2. The server answers one byte: `01` to accept, `00` to refuse.
3. The tracker sends a packet of records. Each record has a timestamp in milliseconds, priority, longitude then latitude (signed, degrees times ten million), altitude, heading, satellites, speed, the number of the reading that caused the record (0 for a periodic one), and groups of numbered readings of 1, 2, 4 and 8 bytes, plus variable-length readings in Codec 8 Extended.
4. The server answers four bytes, big-endian: the number of records in the packet. The tracker deletes those records only if the number matches. Otherwise it sends them again.

Two consequences shape the whole design. The protocol itself produces duplicates after any timeout, so storage must ignore them. And a tracker that was out of coverage uploads its stored records later, sometimes weeks later, oldest first, so old timestamps are normal and not errors.

### 5.2 Traccar

Traccar receives the packet, decodes it and writes each record as a row in its own table `tc_positions`. It is configured (file `deploy/traccar/traccar.xml`) so that:

- it accepts only IMEIs we registered (`database.registerUnknown=false`);
- it listens for the Teltonika protocol only;
- it acknowledges a packet only after its own database write (`server.delayAcknowledgement=true`). Without this, a Traccar restart loses records the tracker has already deleted. A test lost 273 of 600 before the setting and none after;
- it does not store the raw packet on each position (`database.saveOriginal=false`), because a large backlog packet overflowed a column and Traccar then dropped the whole batch;
- it forwards each position as JSON to the application with a shared-secret header, retrying with a doubling delay for about four and a half hours;
- its filters and geocoder are off, so nothing is dropped or looked up silently;
- it runs in UTC.

Trackers are registered in Traccar **without a model**. With a model, Traccar gives several different readings the same name (three different fuel readings all become `fuelUsed`) and one overwrites another. Without a model, model-specific readings arrive raw as `io<number>` and nothing collides.

### 5.3 Into the application: two feeders

**Feeder A, the forward receiver** (`TraccarForwardController`): `POST /internal/ingest/traccar/positions`. It checks the secret before reading the body, limits the body to 64 KB, converts the JSON to a canonical record and calls the sink. It answers 2xx only after the database commit. Bad data is quarantined and still answered 2xx, because a 4xx would make Traccar retry it for ever. At most six writes run at once; others get 503 and Traccar retries.

**Feeder B, the reconciliation tailer** (`ReconciliationTailer`): every 30 seconds it reads Traccar's `tc_positions` from a stored cursor, minus an overlap of 1,000 ids, taking only rows older than 60 seconds so feeder A has had its chance. It passes them through the same adapter and the same sink.

In a quiet system feeder A delivers everything within moments and feeder B finds nothing new. When the application was down, or during a backlog storm, feeder B is what carries the load. A counter records how many records feeder B had to recover, and a platform alert fires when it is not zero.

### 5.4 The canonical record

Every adapter produces the same Java record, `TelemetryRecord`: IMEI, device time, server time, latitude and longitude (null when there is no fix or the value is 0,0), altitude, speed in km/h (Traccar sends knots; the adapter multiplies by 1.852), heading, satellites, whether the fix is valid, the event reading id, priority, a map of readings by semantic key, the source and the source's own reference.

Readings are named by `AvlDictionary`, which maps Teltonika's numbered readings to keys such as `ignition`, `movement`, `ext_voltage_mv`, `odometer_m`, `driver_tag`, `can_rpm`, `can_fuel_level_l`. A reading the dictionary does not know is kept as `io_<number>` with its raw value, so nothing is thrown away.

### 5.5 The sink

`TelemetrySink` runs one transaction per call on the system role:

1. Lock the tracker's row, so a reassignment cannot slip between reading the assignment and storing.
2. Find the client and vehicle from the assignment that was valid at the record's device time.
3. Insert all positions in one multi-row statement with `ON CONFLICT DO NOTHING` on `(device_id, device_time, event_io_id)`.
4. Update the tracker's live row (`device_latest`) only if the record is newer than what is stored.
5. Record which readings this tracker delivers (`device_io_seen`) and when the server last heard from it.
6. Keep the gateway's message as received (`ingest_raw`, 60 days).
7. After commit, publish an in-process event with the new sequence numbers.

Records it will not store go to `position_quarantine` with a reason: unknown IMEI, tracker not active, bad timestamp (before 2020 or more than 10 minutes ahead), no assignment at that time, malformed, or not storable.

### 5.6 Processing

The event wakes `ProcessingScheduler`, which runs `DeviceProcessor` for that tracker. It folds the new positions through `Engine` and writes trips, events, site visits and the tracker's status. Section 9 explains this in full.

### 5.7 To the screen

Triggers on the trip, event and visit tables append small "this changed" marks that two background jobs pick up: one adds report days up again, the other turns new events and visits into alerts by each client's rules.

The browser holds one open stream (`GET /api/v1/stream/positions`). Every three seconds the server re-reads that client's vehicles and sends the ones that changed. The map and lists update in place.

---

## 6. The database

Database `ift`, built by migrations `V1` to `V9`. This section groups the tables by purpose. `progress.md` section 3.4 has every column.

### 6.1 Registry

| Table | Purpose |
|---|---|
| `tenant` | A client. Holds status, a settings document (trip rules, default speed limit), time zone and the AI switch. One reserved internal tenant holds stock and bench trackers |
| `app_user` | A user. `tenant_id` is null for platform staff. Holds the Argon2id password hash, role, status, `token_version`, and failed sign-in counters |
| `refresh_token` | One row per refresh token, stored as a hash, with its family's final expiry |
| `vehicle` | Registration, name, make, model, year, speed limit, settings. Archiving keeps the row and frees the registration |
| `driver`, `driver_tag` | Drivers, and tags with an optional driver. A tag never seen before is created without a driver |
| `device` | A tracker: IMEI, model, client, vehicle, SIM details, status, its id in Traccar, when it was last heard, its silence limit and ignition source. Created only by staff |
| `device_assignment` | The history of which client and vehicle had a tracker, with validity ranges. Database exclusion constraints guarantee one owner per tracker and one tracker per vehicle at any time |

### 6.2 Telemetry

| Table | Purpose |
|---|---|
| `position` | Every stored record. A TimescaleDB hypertable on `device_time` with 7-day chunks. The client and vehicle are stamped at insert. `ingest_seq` is an ever-increasing arrival number |
| `device_latest` | One row per tracker: the newest position, status, current driver tag, `offline_since` |
| `device_io_seen` | Which readings each tracker actually delivers, with a sample value |
| `ingest_raw` | The gateway's messages exactly as received; hypertable, kept 60 days |
| `position_quarantine` | Records that were refused, once per reason and content |
| `ingest_cursor` | Where the tailer has read up to |

### 6.3 Derived data

| Table | Purpose |
|---|---|
| `device_state` | The engine's state after the newest processed position, as JSON with a version, plus the processing frontier and a generation counter |
| `device_checkpoint` | The state as it was about once per hour of device time, so a rewind need not start from the beginning |
| `processing_request` | "Derive this tracker again from this time", written in the same transaction as the change that makes it necessary |
| `trip` | Natural key `(device_id, start_time)`. Open or closed, with distance and its source (CAN, odometer or GPS), idle time, maximum speed, tag and driver |
| `event` | Natural key `(device_id, type, start_time)`. `end_time` is null while the condition lasts. Carries acknowledgement and an optional pointer to the event it was merged into |
| `geofence`, `geofence_visit` | A client's sites, and each stay of a vehicle at a site |

### 6.4 Reports, alerts, operations

| Table | Purpose |
|---|---|
| `report_vehicle_day`, `report_driver_day` | One row per vehicle (or driver) per local day, added up from closed trips and events. Reports read only these |
| `report_dirty` | "Add this client's day up again", appended by triggers |
| `report_insight` | Stored AI answers, keyed by a hash of everything that shaped them |
| `notify_rule` | What a client wants to be told, and who is told |
| `notification` | One row per thing that happened, with its audience |
| `notification_seen` | One "seen up to here" mark per user |
| `notify_queue` | "This just happened", appended by triggers |
| `command_log` | Every command sent to a tracker, with its life and reply. Staff only |
| `ops_alert` | The state of each of the platform's own alerts, so a restart neither repeats nor forgets one |
| `backup_run` | Written by the backup job after each run |

### 6.5 Database roles

| Role | Used by | Rights |
|---|---|---|
| `ift_owner` | Flyway only | Owns the schema |
| `ift_app` | Every client-facing endpoint | Subject to row-level security; owns nothing |
| `ift_system` | Ingest, processing, sign-in, staff endpoints, background jobs | Bypasses row-level security. Reached in code only through `DataSourceConfig.SystemDb` |
| `traccar` | Traccar | Owns database `traccar` |
| `ift_traccar_reader` | The tailer | Read-only on database `traccar` |

### 6.6 Retention

Positions must be kept at least six months, because Zimbabwean law requires heavy vehicles' speed records for that long. The pilot default is 24 months. Compression of old chunks is planned and not yet switched on; it is not needed at pilot volume. Raw gateway messages are kept 60 days and alerts 90 days.

---

## 7. Clients kept apart, and security

Keeping one client's data from another is the one property this product cannot get wrong. It is defended in four layers.

### 7.1 The four layers

1. **Explicit filters.** Every client query names `tenant_id = :tenant`.
2. **Row-level security.** Every client table has a policy `tenant_id = app_current_tenant()`. `TenantTransactionManager` sets the client for each transaction with a transaction-local setting taken from the signed token. With no client set, the function returns null and every query returns no rows. The setting is transaction-local on purpose, so a pooled connection can never carry one client's identity into another request.
3. **Database constraints.** Composite foreign keys such as `(tenant_id, vehicle_id)` make it impossible for a row of one client to reference a row of another.
4. **Tests that fail the build.** `CrossTenantTest` lists every endpoint. For each one it creates data for client B and asserts that a user of client A gets 404 or an empty list for reads, writes and references. It enumerates the application's request mappings by reflection, so **adding or removing an endpoint without updating the list fails the build**. `RowLevelSecurityTest` checks the database directly, including a catalogue check that every table the client role can reach has a policy or sits behind a client-filtered view.

### 7.2 The hypertable trap

TimescaleDB stores a hypertable as many chunk tables. Chunks copy the hypertable's grants but **not its row-level security**. If the client role had any grant on `position`, a client could read every client's rows by naming a chunk directly. A test found this and proves it stays fixed.

So the client role has no grant on `position` at all. Clients read positions through the view `position_tenant`, a `security_barrier` view that filters by the current client.

**Rule for every future hypertable: never grant it to `ift_app`; give clients a filtered view.**

### 7.3 Where a record's client comes from

Only from our registry. A tracker says nothing trustworthy about who owns it, so the sink looks up the IMEI in `device` and takes the client from the assignment valid at the record's time. A record from an IMEI we do not know goes to quarantine.

### 7.4 Sign-in and sessions

- Passwords are hashed with Argon2id. At most four hashes run at once, so a flood of sign-in attempts cannot exhaust the processor. An unknown email is checked against a dummy hash, so the answer takes the same time and reads the same.
- The access token is a signed token (HS256) valid 15 minutes, carrying the user id, client id, role and email.
- **Every request checks the token against the user's live row:** role, status, the client's status and `token_version`. A disabled user, a demoted administrator or a user of a suspended client loses access at once, not when the token expires.
- The refresh token is 256 random bits, stored as a hash, valid 30 days, and **single use**. Using it returns a new one. Using an old one again is treated as theft and ends the whole session family. A session ends 90 days after sign-in however often it is refreshed.
- Any password, role or status change raises `token_version` and ends that user's sessions.
- Limits: 10 sign-in attempts a minute per source address; after 5 wrong passwords from one address that address is refused for that account for 15 minutes; the account itself locks only after 50 failures from everywhere, so nobody can lock an owner out by guessing.
- These limits are held in memory, which is correct for one application instance only.

### 7.5 Other defences

- The internal ingest endpoint is reachable only on the container network, checks its secret first with a constant-time comparison, and refuses everything if the secret is missing or shorter than 32 characters. Every other `/internal/**` path is denied. Caddy answers 404 for `/internal/*` and `/actuator/*`.
- Request bodies are limited to 256 KB (64 KB for ingest).
- Placeholder secrets beginning `change-me` are refused at start-up.
- The backend accepts browser requests only from the origin in `FRONTEND_ORIGIN`.
- The forwarded-address header is believed only from a private address, so a caller cannot invent an address to escape the sign-in limits.
- The application container receives only the secrets it uses, not the database superuser's or Traccar's database password.
- Validation errors name the field and its rule and never repeat the rejected value, so a password that is too short does not come back in an answer.
- Caddy sets HSTS, forbids framing and content-type sniffing, and sends a content security policy that allows this site plus map tile images.

### 7.6 Known security gaps, carried forward by name

| Gap | When it is to be decided |
|---|---|
| The refresh token is in the browser's `localStorage`, readable by any script on the page | Security review before go-live; the alternative is an `HttpOnly` cookie with same-site serving and CSRF protection |
| Only one staff account exists, with no second factor | Before go-live |
| Users are created with a password the administrator types; there are no invitations by email | After an email service is chosen |
| Email addresses are unique across all clients, so "already in use" reveals that an address exists | With invitations |
| The running application holds the schema owner's password for Flyway | Make Flyway a one-shot job |
| The tailer's database role can read every Traccar table, not only the two it needs | Before go-live |
| The link between tracker and server is not encrypted | Phase 8; Traccar's support for TLS on this port is unconfirmed |

---

## 8. Ingest in detail

Goal: every record a tracker sends ends up exactly once in `position`, stamped with the right client, through restarts, duplicates and weeks-late uploads.

### 8.1 The rules of the sink

- **Idempotency key:** `(device_id, device_time, event_io_id)`. The same record arriving twice, by either feeder or by a tracker's resend, is stored once.
- **Two orders.** `ingest_seq` says what is new. `device_time` says in what order things happened. Never confuse them.
- **The live row never moves backwards.** `device_latest` is updated only by a record newer than the stored one. A backlog from last week does not move the truck on the map.
- **One call equals the same records one at a time.** The fold inside the sink follows record order, and a test compares field by field.
- **A bad record costs only itself.** If the database refuses a value, the call falls back to one record per transaction and quarantines the bad one as `NOT_STORABLE`.
- **Values are cleaned before storage:** out-of-range coordinates mean no fix, heading is taken modulo 360, at most 200 readings, NUL characters removed.
- **A reassignment is atomic with respect to ingest.** The sink locks the tracker row (`FOR NO KEY UPDATE`, in id order); assign, activate, retire and reinstate take the same row `FOR UPDATE`. A record is stamped either before the reassignment (and re-stamped by it) or after it.
- **A retired tracker's late records** are judged by the assignment at their device time: records from before retirement are stored for the client that had the tracker, and records after it are quarantined.
- **Lock order** is fixed (positions sorted by IMEI, time, event; then one update per tracker in id order) because the soak test found a real deadlock between the two feeders. Up to three attempts follow a lock failure.

### 8.2 The tailer's traps

Each of these was found by a test and is now guarded.

| Trap | Guard |
|---|---|
| Traccar 6.8 and later turns `tc_positions` into a TimescaleDB hypertable by itself, and 6.18 enables chunk skipping on `id`. On TimescaleDB 2.32 that plans `id > cursor` as always false, so the tailer saw nothing | The reader pool runs `SET timescaledb.enable_chunk_skipping = off`. **Re-check on every Traccar or TimescaleDB upgrade** |
| Rows commit out of id order, so a young row can have a lower id than rows already read | The tailer reads in id order and stops at the first row younger than its lag; the cursor is saved per page |
| Traccar's table layout could change in an upgrade | At start-up the tailer compares the columns and types it reads with the database catalogue. On a mismatch it logs an error, sets a gauge to 0 and refuses to run |
| Traccar running in a time zone other than UTC would store every record twice, hours apart | Compose pins UTC; the tailer stops if a row's server time is ahead of now |
| A tracker's reply to a command arrives from Traccar looking like a position, with the last known place copied in | Both feeders recognise the `result` attribute and hand it to the command log instead |

### 8.3 What the tests proved

All through real Traccar and real PostgreSQL, driven by the simulator:

| Test | Result |
|---|---|
| Application stopped while the tracker keeps sending | All 300 records stored 14 to 45 seconds after restart, none twice |
| Crash in the middle of a tailer batch | The page rolls back whole, the next run completes it |
| Traccar restarted mid-stream | 600 of 600 stored once |
| 10,000-record backlog, oldest first | 10,000 of 10,000 |
| Out-of-order arrival | The live position does not move back |
| Tracker reassigned while its records arrive | No record left with the old client |
| 50 trackers, 24 hours each | 133,469 of 133,469 stored once; the tailer recovered about 128,000 in one run at about 250 a second |

### 8.4 Measured rates (development laptop, Docker Desktop on Windows)

| What | Rate |
|---|---|
| Traccar storing one tracker's positions | About 12 a second |
| Traccar intake, 50 trackers uploading backlogs together | About 96 records a second |
| Sink, one record per call | About 100 a second with one caller, 370 to 470 with six |
| Sink, 1,000 records per call | 3,900 to 4,500 a second; 5,200 to 6,700 for duplicates |
| Forward endpoint | 276 to 358 a second |

None of these is a production figure. They must be measured again on the real server.

---

## 9. The processing engine

Goal: turn raw positions into what dispatchers use, in a way that gives the same result however the positions arrived.

### 9.1 The one rule

Every detector is a **pure function**: `fold(state, position) -> (state, outputs)` over positions ordered by device time. `Engine.fold` reads no clock, no database and no network. All detectors share one state object, `EngineState`, stored as JSON with a version number.

This single rule is what makes the rest possible: replaying the same positions always gives the same trips and events, so history can be recomputed safely at any time.

### 9.2 One run

`DeviceProcessor.process(deviceId)` is one run for one tracker in one transaction:

1. Lock the tracker's `device_state` row. Two runs for one tracker can never overlap, and because the lock is in the database it also holds across several application instances.
2. Read the positions that arrived since the last run.
3. Decide: forward or rewind.
4. Fold, then write trips, events, visits, tags, checkpoints, the new state and the live status.

Runs for different trackers do not wait for each other, and processing shares no lock with ingest.

### 9.3 Forward or rewind

- **Forward:** every new position is later than the frontier (the newest processed position). Fold on from the saved state. This is the normal case and costs almost nothing.
- **Rewind:** a new position is earlier than the frontier (a late backlog), or someone asked for it (`processing_request`), or the state was written by an older engine version. Take the newest checkpoint at or before the earliest affected time and replay from there.

Each run stamps what it writes with a new `generation`. After a rewind, rows from that time on that the replay did not write again are deleted, because the new history no longer contains them.

**Rows are upserted by natural key**, so a trip or event keeps its id across a replay. That is why an acknowledgement or a driver attribution survives a rewind.

**Checkpoints** are saved about once per hour of device time, and thinned to one a day after 14 days. They are used instead of trip boundaries because a long-haul truck can drive for many hours without one.

**A rewind waits for quiet, but not for ever.** Backlogs arrive in bursts, so a rewind is put off until the tracker has been quiet for 30 seconds, and runs anyway once the oldest waiting position has waited 2 minutes. The second half was added after a demo showed that a tracker reporting every second never went quiet and was never processed.

**Changing the engine's logic:** raise `EngineState.VERSION` (currently 1). Within a minute of the new version starting, the sweep derives every tracker again from nothing.

### 9.4 What starts a run

`ProcessingScheduler`: the sink's event, a wake after a request, a pass every second, and a sweep every 60 seconds that finds trackers with unprocessed positions or open requests (this covers a crash between storing and processing). Two worker threads.

### 9.5 Status

From the newest record:

| Status | Rule |
|---|---|
| `MOVING` | Ignition on, speed above 5 km/h |
| `IDLING` | Ignition on, at or below 5 km/h |
| `PARKED` | Ignition off |
| `NO_GPS` | Reporting, but no valid fix for 10 minutes |

`OFFLINE` is the one status the fold cannot know, because silence is the absence of a record. `OfflineCheck` runs every 60 seconds outside the fold, compares when the server last stored anything from the tracker with the limit, sets `offline_since` and raises one event. The default limit is 7,320 seconds (twice an hourly parked report plus a two-minute send interval), and can be set per tracker.

A reader shows `OFFLINE` whenever `offline_since` is set, whatever the stored status says. The live view adds two values that are never stored: `NO_TRACKER` and `NO_DATA`.

Ignition comes from the ignition reading when the tracker sends it and from the movement sensor otherwise. Staff can force either per tracker, which derives that tracker's history again.

### 9.6 Trips

- **Start:** ignition on and movement.
- **End:** ignition off for 300 seconds, or no data for 3,600 seconds.
- **Discarded:** trips under 500 metres or 300 seconds.
- **Distance,** in order of preference: the change in CAN mileage, the change in the GPS odometer, the sum of straight lines between valid fixes (ignoring jumps that imply more than 200 km/h).

Behaviour worth knowing:

- A trip is written `OPEN` from its first record, so a live screen can show it.
- The record with ignition off writes it `CLOSED` at once. If the ignition returns within 300 seconds the same row is reopened. Waiting instead would leave finished trips open for up to an hour, because a parked tracker reports rarely.
- After a silence of an hour or more the trip ends at the last record before the silence.
- A GPS jump is believed once three records in a row agree with the new place.
- When a record's client or vehicle differs from the previous record's, everything open is closed and the state starts again. A trip never spans two clients.
- The rules are per client and set by staff. **A change applies from then on. It is applied to the past only when staff ask for it** (`?reprocess=true`). The same holds for a vehicle's speed limit.

### 9.7 Overspeed

- **Server side:** the limit is the vehicle's, else the client's default, else 100 km/h. An event opens at the second consecutive record over the limit and starts at the first. It closes when speed falls below 97% of the limit, at ignition off, at a silence, or at a change of client.
- **Tracker side:** records caused by reading 255 become `DEVICE_OVERSPEED` events.
- **Linking:** when both describe the same episode (30 seconds' tolerance), the tracker's row is kept with `merged_into` set and left out of lists, so the user sees one event.

### 9.8 Drivers

- A non-zero tag value sets the tracker's current tag. An unknown tag is created with no driver and raises `UNKNOWN_TAG`.
- The tag is cleared at ignition off.
- A trip's driver is the last tag seen during it. A trip with no tag raises `NO_DRIVER_TAG` only where the vehicle is flagged as requiring one.
- **Attribution is sticky.** Once a trip has a driver, giving the tag to someone else later does not change who drove last month. A trip without a driver gets one when its tag gets one.
- The engine reacts to a change in the tag value, so it works whether a tracker sends the tag on every record or only on change. Which of the two real trackers do is still a bench question.

### 9.9 Engine data

`GET /vehicles/{id}/telemetry` returns each engine reading with its value, unit, time and source, or `available: false`. Every reading is optional per vehicle, because what a truck delivers depends on its make and model. Mileage prefers the CAN value, then the tracker-counted value, then the GPS odometer.

### 9.10 Sites

Site visits are derived by the same engine, so they are replayed, rewound and idempotent by the same machinery.

- A stay starts at the first of two consecutive fixes inside the site.
- It ends at the first of two consecutive fixes more than 30 metres clear of it, so GPS wander at a fence opens and closes nothing.
- Shapes are tested in Java (`Zone`): a circle by distance, an outline by ray casting inside its bounding box. PostGIS is not used, because the database image does not have it and a client has at most 200 sites.
- A new site counts from now, or from up to 366 days back when asked, in which case the client's trackers are derived again from then.
- Place names on trips are worked out when the trip is read, so renaming a site renames past trips.

### 9.11 The scenario suite

`ScenarioSuiteTest` runs 17 recorded scenarios (5,096 positions). Each is three files in `backend/app/src/test/resources/scenarios/`: what it shows, the positions in arrival order, and the trips and events the client should see. The suite stores and processes each, compares, then derives everything again from nothing and requires the same rows with the same ids.

The scenarios: `short-hops`, `long-haul-fuel-stop`, `fuel-stop-engine-off`, `ignition-flicker`, `coverage-gap-mid-trip`, `silence-splits-trip`, `backlog-a-day-late`, `backlog-mid-trip`, `no-fix-stretch`, `short-trips-not-wanted`, `overspeed-tracker-and-server`, `overspeed-vehicle-limit`, `overspeed-client-limit`, `driver-tags`, `no-driver-tag`, `harsh-driving`, `power-unplug`.

To add or re-record one:

```
mvn test -pl app -am -Dtest=ScenarioSuiteTest -Dift.scenarios.record=true
```

Then read the diff of the expected files before committing. **That diff is the review of any change to the engine.**

---

## 10. What users can do: features and API

All paths are under `/api/v1`. `progress.md` section 3.5 lists every parameter.

### 10.1 Sign-in

`POST /auth/login`, `POST /auth/refresh`, `POST /auth/logout`, `GET /me`, `POST /me/password`.

### 10.2 Client endpoints

| Area | Endpoints | Notes |
|---|---|---|
| Live fleet | `GET /fleet/summary`, `GET /fleet/vehicles`, `GET /fleet/vehicles/{id}` | "Today" is the day in Africa/Harare |
| Registry | `/vehicles`, `/drivers`, `/tags`, `PUT /tags/{id}/driver`, `/users`, `GET /devices` | `/vehicles` is the registry view without position; `/fleet/vehicles` is the live view. They are separate on purpose, so edit screens do not depend on telemetry |
| History | `GET /vehicles/{id}/positions`, `GET /vehicles/{id}/telemetry` | Default the last 24 hours, at most 31 days; default 2,000 points, at most 5,000. Longer ranges return one fix per time bucket and say so |
| Trips | `GET /trips`, `GET /trips/{id}`, `GET /vehicles/{id}/trips` | A trip comes with its path and the events on it. An open trip of a silent tracker is marked `trackerOffline` |
| Events | `GET /events`, `GET /events/{id}`, `POST /events/{id}/acknowledge` | The first acknowledgement stands; viewers cannot acknowledge |
| Sites | `/geofences`, `GET /geofences/visits` | Writing: administrator or dispatcher |
| Reports | `GET /reports/overview`, `GET /reports/export`, `GET /reports/pdf`, `/reports/insights` | At most 366 days |
| Alerts | `GET /alerts`, `GET /alerts/unread`, `POST /alerts/seen`, `/alerts/rules` | Shared rules: administrator or dispatcher. A rule for oneself: any user |
| Live | `GET /stream/positions` | Server-Sent Events |

### 10.3 Staff endpoints (`/platform/...`)

| Area | Endpoints |
|---|---|
| Clients | `/platform/tenants` (create, edit, suspend, reactivate), `.../settings` (trip rules, default speed limit), `.../reporting` (time zone, AI switch), `.../users`, `.../vehicles` |
| Trackers | `/platform/devices` (create by IMEI, activate, assign, retire, reinstate), `.../assignments`, `.../settings`, `.../reprocess`, `.../diagnostics` |
| Commands | `GET`, `POST` and `DELETE` on `/platform/devices/{id}/commands` |
| Bench | `/platform/devices/{id}/bench-report`, `/platform/devices/{id}/records` |
| Operations | `GET /platform/ops/status`, `POST /platform/ops/test-alert` |

Staff get 403 on client endpoints, and client users get 403 on staff endpoints.

### 10.4 The life of a tracker

1. Staff create it by IMEI. The check digit is validated; an all-zero IMEI is refused. It starts in stock, owned by the internal tenant.
2. Staff activate it. The registry is changed first and Traccar is told second. If Traccar cannot be reached the answer is 502, and the sync job (every 5 minutes) repairs it.
3. Staff assign it to a client and a vehicle, optionally from a past time. Backdating more than 90 days needs an explicit confirmation, because a mistyped year would re-stamp years of positions. Positions already stored from that time on move to the new client, and trips and events are derived again.
4. Staff can retire it (disabled in Traccar, never deleted) and reinstate it.

Every step is safe to repeat.

### 10.5 The live stream

One connection carries: a `snapshot` of every vehicle of the client; then `vehicles` (those that changed, at most every 3 seconds); `removed` (ids); `alerts` (only the newest alert id, never alert content); a comment line every 20 seconds to keep the connection alive; and `expired` after an hour or as soon as the token stops being valid, after which the browser reconnects with a fresh token.

The browser's built-in `EventSource` cannot send an authorisation header, so the frontend reads the stream with `fetch`. The token travels in a header and never in the address.

### 10.6 Alerts for clients

- **A rule** is a kind of happening, optionally one site and one vehicle, and an audience: everyone, administrators and dispatchers, administrators, or only the maker.
- **Seven kinds:** arrives at a site, leaves a site, over the speed limit, harsh driving, tracker silent, tracker power disconnected, unknown or missing driver tag.
- **Every new client starts with three rules:** overspeed to everyone; silent tracker and power disconnected to administrators and dispatchers.
- **How an alert is made:** triggers append to `notify_queue` in the transaction that wrote the event or visit, and only for a row that is genuinely new, so a replay tells nobody twice. `NotificationDispatcher` takes the queue every 5 seconds, finds the matching rules and writes one `notification` per happening.
- **What is not news:** anything from before the rule was made or last switched on; anything older than 12 hours when it is recorded, so a tracker emptying a week of backlog does not flood the bell; a second overspeed, harsh-driving or tag alert for the same vehicle within 5 minutes.
- **Read state** is one "seen up to here" id per user, not a row per user per alert.

### 10.7 Reports

**Reports never read trips.** Triggers on `trip` and `event` append a mark (client, day) to `report_dirty`. `ReportRollup` takes marks and, for each client-day, deletes and re-inserts that day's rows in the two per-day tables under an advisory lock. A report first brings its own period up to date, so it is never behind what was stored when it was asked for, and a background job keeps the marks short. Days are the client's local days.

Measured on a development laptop for one client with 200 vehicles and a year of history (438,000 trips, 146,000 events):

| Period | Report | The same sums straight from trips and events |
|---|---|---|
| 30 days | 68 ms | 39 ms |
| 90 days | 70 ms | 118 ms |
| 365 days | 114 ms | 506 ms |

Read this honestly: for 30 days the pre-added tables are no faster. Their value is that the time barely grows with the period or the history.

The first design was slower than reading the raw trips (306 ms, 1,092 ms and 4,556 ms). The lesson recorded in the plan: **measure a pre-aggregated design against the plain query before keeping it.**

**CSV** files are UTF-8 with a byte-order mark so Excel opens them correctly, and cells that would run as formulas are made text.

**PDF** (`ReportPdf`, Apache PDFBox 3.0.8) is drawn on the server, so the same code can later attach it to a scheduled email. It uses Helvetica without embedding, so a month's report is about 3 KB; a letter outside Western European is written without its accent or as "?". A year of 200 vehicles is 10 pages and 29 KB.

**AI summary** (`ReportInsights`, the official Anthropic Java SDK, default model `claude-opus-5-5`). Three switches, all off by default: an API key in the deployment, the client's flag set by staff, and the caller's role. Only the report's figures leave the server: no positions, coordinates, phone or licence numbers. Drivers are sent as "Driver 1", "Driver 2" and the names are put back on our side. Answers are stored under a hash, so the same question about the same figures is paid for once, and each client has a daily limit of new answers (default 50). **It has never called the real provider.**

### 10.8 Commands to trackers

- **Life of a command:** `QUEUED` until the tracker is connected, `SENT`, then `ANSWERED`, or `NO_REPLY` after 60 seconds, or `EXPIRED` if the tracker never connects before the chosen expiry (default 1 hour, at most 24), or `CANCELLED`.
- **One command per tracker in flight,** because a reply carries no reference to the command it answers.
- **Our queue, not Traccar's.** Every command is sent with `noQueue`, so the expiry is ours.
- **Only allowed words may be sent:** `getinfo`, `getver`, `getgps`, `getimeiccid`, `getparam`, `setparam`. It is a list of allowed words, not forbidden ones, because Teltonika has many commands that control a vehicle.
- `setparam` on parameters 2000 to 2099 (APN, server address) needs an explicit confirmation: a wrong value cuts the tracker off until someone visits the truck.
- Every command is recorded in `command_log`.

### 10.9 Bench tools

For the day real trackers arrive: a bench report per tracker (records a day, late records, delay from record to arrival, longest gaps, every reading with its range, tags, event records, refused records, bytes per record), a record export, and `deploy/bench/compare-flespi.py`, which lines our decoding up with flespi's reading by reading. The person at the bench follows `docs/bench-runbook.md`.

### 10.10 The platform watching itself

`ops/` checks seven things once a minute and needs no monitoring server:

1. No records arriving while trackers are expected online.
2. The forwarder is missing records (the tailer recovered some in the last 30 minutes).
3. The tailer is not running, or Traccar's tables changed.
4. Trips and events are more than 10 minutes behind.
5. Disk at 80%.
6. The backup failed or is older than 26 hours.
7. The certificate is not accepted by browsers or has under 14 days left.

"Expected online" means in service, heard from within 30 minutes, and with ignition on or moving in its last record. Silence from a parked fleet is normal and is not an outage. Known false alarm: with only one truck on the road, that truck driving out of coverage looks like an outage; `IFT_ALERT_MIN_EXPECTED` raises the number it takes.

Delivery is one webhook, in `ntfy` format (a push to a phone) or Slack-style JSON: when an alert starts, every 6 hours while it lasts, and when it ends. Messages hold counts and durations only.

What it cannot do is report that the whole server is down. That needs an outside uptime check on `/healthz` and on the tracker port.

---

## 11. The frontend

### 11.1 Structure and routing

`App.tsx` is a session gate and a small path router. Client users get: `/dashboard`, `/vehicles`, `/vehicles/{id}`, `/trips`, `/drivers`, `/events`, `/alerts`, `/sites`, `/reports`, `/users` (administrators only). Staff get `/clients`, `/clients/{id}`, `/devices`, `/devices/{id}`. Which set a user gets follows from their role.

Client users are wrapped in `LiveFleet`, which opens the stream once and keeps every screen's vehicle list current. Staff are not, because staff have no fleet.

### 11.2 The session

- The access token lives in memory only.
- The refresh token and the user are in `localStorage` under `ift.session`, so a reload stays signed in.
- Because refresh tokens are single use, **refreshing must happen in exactly one place at a time**: one promise per tab, and one tab at a time through the Web Locks API (lock name `ift-token-refresh`). A tab that waited re-reads the stored token before using it. Break this and users are signed out at random, because the second refresh looks like theft to the server.
- After a password change the server ends all sessions, and the page returns to sign-in with a notice.

### 11.3 Hooks and shared pieces

- `useLoad` fetches and reports loading, error and data.
- `useAction` runs a write and reports busy and error.
- `Field` wraps an input in a label with an optional hint inside it. The hint is therefore part of the accessible name, which matters when writing tests.
- `Dialog` carries its title as accessible name.

### 11.4 Design traps already met

- The base stylesheet sizes every `svg` as an 18-pixel icon. That shrank Leaflet's drawing layer (paths drawn but invisible) and later the report chart. `app.css` exempts both. **Any new `svg` that is not an icon needs the same exemption.**
- Do not search `styles.css` with a tool that prints whole lines: it is minified and one match dumps the file.
- Times are shown in Central Africa Time through `lib/format.ts`. The Sites and Reports screens assume that zone for "today" and for the date pickers, while the server counts days in the client's own zone; they differ only for a client outside CAT.

### 11.5 Settings

| Variable | Purpose |
|---|---|
| `VITE_API_BASE_URL` | Where the API is when it is not on the page's own origin |
| `VITE_MAP_TILE_URL`, `VITE_MAP_TILE_ATTRIBUTION` | The contracted map tile provider |
| `VITE_DEV_API` | Where the development server passes `/api` (default `http://localhost:8080`) |

Without a tile URL the map uses the public OpenStreetMap servers, which is acceptable for development only.

---

## 12. Running it: development, production, tests

### 12.1 The development stack

Needs Docker, Java 21 with Maven, Node 20.19 or newer, and Python 3 for the demonstration data.

```powershell
deploy/new-env.ps1 -AdminEmail admin@example.test
docker compose -f deploy/docker-compose.dev.yml --env-file deploy/.env up -d
```

`new-env.ps1` (or `new-env.sh`) writes `deploy/.env` with random secrets. The stack is PostgreSQL and Traccar; the application is run from the jar, or in a container with `--profile app`.

```powershell
Set-Location backend
mvn -q package -DskipTests
java -jar app/target/app-0.1.0-SNAPSHOT.jar
```

```powershell
Set-Location frontend
npm ci
npm run dev
```

`python deploy/seed-demo.py` creates two demonstration clients (Zambezi Haulage with three trucks, Limpopo Freight with two), prints one simulator command per truck, and writes the demonstration sign-ins to `deploy/.env.demo`.

Host ports are variables: `IFT_PG_PORT`, `IFT_APP_PORT`, `IFT_TRACKER_PORT`, `IFT_TRACCAR_WEB_PORT`.

### 12.2 Environment variables

Secrets, all in the git-ignored `deploy/.env`: `POSTGRES_PASSWORD`, `IFT_OWNER_PASSWORD`, `IFT_APP_PASSWORD`, `IFT_SYSTEM_PASSWORD`, `TRACCAR_DB_PASSWORD`, `IFT_TRACCAR_READER_PASSWORD`, `IFT_INGEST_SECRET`, `IFT_JWT_SECRET`, `IFT_ADMIN_EMAIL`, `IFT_ADMIN_PASSWORD`, `TRACCAR_ADMIN_EMAIL`, `TRACCAR_ADMIN_PASSWORD`.

Optional: `FRONTEND_ORIGIN`, `IFT_ENVIRONMENT`, `IFT_ALERT_WEBHOOK_URL`, `IFT_ALERT_WEBHOOK_FORMAT`, `IFT_ALERT_WEBHOOK_TOKEN`, `IFT_ALERT_MIN_EXPECTED`, `IFT_BACKUP_EXPECTED`, `IFT_TLS_HOST`, `IFT_TLS_CONNECT`, `IFT_AI_API_KEY`, `IFT_AI_MODEL`, `IFT_AI_EFFORT`, `IFT_AI_SEND_DRIVER_NAMES`, `IFT_AI_DAILY_LIMIT`.

Tunable behaviour is in `backend/app/src/main/resources/application.yml` under `ift.*`, each with a comment saying why it has its value.

### 12.3 The production stack

`deploy/docker-compose.prod.yml` with five services and memory limits: Caddy 128 MB, application 1,024 MB (768 MB heap), Traccar 1,152 MB (768 MB heap), PostgreSQL 1,024 MB, backup 256 MB. Logs are capped at 50 MB a service.

PostgreSQL is started with `max_connections=80`. The rehearsal found that under a 1 GB limit the image's own tuning allows only 25 connections, of which Traccar holds 20, so the application could not start at all.

`deploy/Caddyfile`: `/api/*` to the application with the stream flushed at once; `/internal/*` and `/actuator/*` answer 404; `/healthz` for the outside check; built files under `/assets/` cached for good, and a file that does not exist there is a 404 rather than the page.

`deploy/prod/`: `setup-server.sh` (Ubuntu 24.04: Docker, swap, automatic security updates, firewall, SSH by key only), `new-prod-env.sh`, `deploy.sh`, and `docker-compose.rehearsal.yml` for rehearsing on a development machine. Docker publishes container ports past `ufw`, so the compose file is what really decides what is reachable.

### 12.4 Backups

`deploy/backup/` is a container built on the database's own image, so the dump and restore tools always match the server.

- Every night at 01:30 UTC: a dump of both databases, each piped straight into `age` for a public key; a manifest with versions, sizes, checksums and row counts; upload with `rclone` to any S3-style storage; the upload read back and compared; backups older than 30 days removed.
- **The server holds only the public key. It cannot read its own backups**, and neither can anyone who takes the storage credentials from it.
- Each run is recorded in `backup_run`, and the application alerts on a failed or stale backup. A run with no destination configured is recorded as failed: a dump that never left the server is not a backup.
- Restore refuses to start unless the checksums match, the key opens every dump, the TimescaleDB version matches and both databases are empty.
- `deploy/.env` is not in the backups. Keep a copy in a password manager.

### 12.5 Release pipeline

`.github/workflows/ci.yml` runs on every push to `main` and on pull requests, with three jobs: `backend` (`mvn verify`), `frontend` (`npm ci`, `npm run build`), `browser` (the Playwright tests). All three have passed on GitHub.

`.github/workflows/release.yml` runs on a tag `v...`: it builds the three images, pushes them to the GitHub container registry and, once the repository variable `DEPLOY_HOST` exists, copies `deploy/` to the server and runs `deploy.sh`. The server's `.env` is never copied or overwritten. **It has never run.**

### 12.6 Tests

| Suite | What it proves | How to run |
|---|---|---|
| Codec (21) | The wire format, including a 10,000-record round trip | `mvn verify` in `backend/` |
| Simulator (56) | The fake tracker and its scenarios | same |
| `RowLevelSecurityTest`, `CrossTenantTest` | Clients are kept apart, in the database and at every endpoint | same |
| `AuthTest`, `LoginRateLimiterTest` | Sign-in, sessions, lockout, token reuse | same |
| `IngestTest`, `IngestHardeningTest`, `AdapterTest` | The sink's rules and the adapters | same |
| `TraccarGatewayTest` (16) | The real Traccar container end to end; about 12 of the build's 15 minutes | same |
| `EngineTest`, `ProcessingTest`, `ProcessingSchedulerTest`, `ScenarioSuiteTest`, `EngineSitesTest`, `ZoneTest` | The engine | same |
| `FleetApiTest`, `GeofenceTest`, `ReportsTest`, `ReportPdfTest`, `ReportInsightsTest`, `NotificationsTest`, `CommandsTest`, `CommandPolicyTest`, `BenchReportTest` | The features | same |
| `AlertRulesTest`, `CertificateCheckTest`, `OpsAlertsTest` | The platform's own alerts | same |
| Soak and benchmarks (`IngestBenchmark`, `ReportBenchmark`) | Rates and zero loss at volume | `mvn verify -pl app -am -Dgroups=soak -Dift.test.excluded=none`, with `-Dsoak.trackers=50 -Dsoak.hours=24` for the full soak |
| Browser tests (10) | The built frontend against a whole stack | see below |

`mvn verify` starts PostgreSQL and Traccar in containers, so Docker must be running. Docker Engine 29 needs Testcontainers 1.21.4 or newer, which is pinned in `backend/pom.xml`.

### 12.7 Browser tests

```powershell
Set-Location frontend
npx playwright install chromium
npm run e2e:up
npm run e2e
npm run e2e:down
```

`e2e:up` starts a second copy of the development stack as project `intrafleettech-e2e`, with the application in a container, on its own ports (8091 API, 5439 database, 5037 tracker, 8092 Traccar web; the frontend is served on 4174), with its own generated secrets in `deploy/.env.e2e`. It never touches the development stack or `deploy/.env`.

- `smoke.spec.ts`: a wrong sign-in is refused; a client's fleet loads; one client cannot open another's vehicle, on the page and through the API.
- `staff.spec.ts`: one story in seven steps, from staff signing in to a client being set up, a tracker activated, assigned, commanded, retired and reinstated, a vehicle archived, a password changed, and the client suspended and reactivated.

Things to know:

- Tests run one at a time and never retry. The server allows ten sign-ins a minute from one address, counted per clock minute; a sign-in refused for that reason waits for the next minute once.
- No traces and no HTML report are kept, because both record what was typed.
- Requests to anything but the machine itself are blocked, so no map tile is fetched.
- The stack is told the frontend's origin (`FRONTEND_ORIGIN`); without it the application answers a browser's sign-in with 403.
- Set `IFT_E2E_SHOTS` to a folder to keep a picture of each screen.
- Not covered yet: trips, drivers, events, alerts, sites and reports. They need simulated driving in the test stack.

---

## 13. Built for scale

The pilot is under 20 vehicles on one small server. The design choices below are what let it grow without being rewritten. This section separates three things: what the design already gives, what was measured, and what must change at each size. Figures marked as arithmetic are worked out from estimates and are not measurements.

### 13.1 How much data a fleet makes

The planning estimate is 1,200 to 2,000 records per truck per day, with 250 to 700 bytes per stored row. Neither has been measured on a real tracker.

| Fleet | Records a day | Average a second | Stored a day before compression |
|---|---|---|---|
| 20 | 24,000 to 40,000 | under 1 | 6 to 28 MB |
| 100 | 120,000 to 200,000 | 1.4 to 2.3 | 30 to 140 MB |
| 500 | 600,000 to 1,000,000 | 7 to 12 | 150 to 700 MB |
| 2,000 | 2.4 to 4 million | 28 to 46 | 0.6 to 2.8 GB |
| 10,000 | 12 to 20 million | 140 to 230 | 3 to 14 GB |

This table is arithmetic from the estimates. Averages hide bursts: after a network outage every tracker uploads its backlog at once.

### 13.2 What the design already gives

**The gateway can be replaced.** Everything downstream of ingest sees only the canonical record. A second adapter (`AvlRecordAdapter`, for our own codec) already exists beside the Traccar one. Writing an own gateway, or moving to a hosted one, does not touch trips, reports or screens.

**Storage is idempotent and set-based.** A call of any size is one lock, one read, one multi-row insert and one statement for the live rows. That is why a backlog page of 1,000 records takes a quarter of a second rather than four. Duplicates cost almost nothing.

**Loss is designed out, not hoped away.** Two feeders into one sink, acknowledgement only after the database write, and a reconciliation job that proved it can recover over 100,000 records in one run.

**Positions are a time-partitioned table.** A hypertable with 7-day chunks keeps recent data in memory-sized pieces, lets old chunks be compressed or dropped whole, and keeps inserts fast as history grows.

**Processing is per tracker and lock-free between trackers.** The lock is a database row, so it holds across several application instances. Two instances could process different trackers at the same time today without a code change in the processor.

**Processing is incremental.** In the normal case a run folds only the new positions from a saved state. History is never re-read unless something late arrives.

**Everything derived can be recomputed.** Because the fold is pure and rows are upserted by natural key, trips and events can be rebuilt from positions at any time, at about 46,000 positions a second on a laptop. A year of one truck is about 16 seconds. This makes engine changes, rule changes and repairs safe at any size.

**Reports do not grow with history.** They read one row per vehicle per day. A year for 200 vehicles took 114 ms.

**Alert read state is constant per user.** One "seen up to here" mark instead of a row per user per alert, so a client with many users and many alerts costs no more.

**Change marks instead of scans.** Reports and alerts learn what changed from small queue tables filled by triggers in the same transaction, taken with skip-locked deletes. Neither job scans the trip or event tables, and both take their work in a way that tolerates a second worker.

**Long-lived connections are cheap.** The stream runs on a virtual thread per connection, with no thread pool to size.

**Clients share one schema.** Adding a client is one row, not a new database. Every composite index on a client table starts with `tenant_id`.

### 13.3 What is deliberately single-instance today

These are correct for one application process and must be changed before a second one runs.

| Piece | Why it assumes one instance | What it needs |
|---|---|---|
| Sign-in rate limiter | Counters are in memory | A shared store, or the database |
| Live stream | Each connection polls the database every 3 seconds; no fan-out between instances | Share one read per client between connections first; a message store when there are two instances |
| The in-process "positions ingested" event | Only the instance that stored the record is woken | Harmless: the sweep and the one-second pass pick the work up, at up to a second's delay |
| The reconciliation tailer | One cursor, one reader | Run it on one instance only, or take a lock |
| Command dispatcher, Traccar sync, ops watch | Scheduled in every instance | Commands already take a per-tracker advisory lock; the others should run on one instance or take a lock. Not reviewed for two instances |

### 13.4 Known bottlenecks, in the order they will be met

| # | Bottleneck | Evidence | Planned answer |
|---|---|---|---|
| 1 | **Traccar's storage rate.** About 12 positions a second per tracker and about 96 a second in total | Measured on a laptop | Measure on the real server first. Then tune Traccar, give it its own server, run two, or write the own gateway on the `codec` module |
| 2 | **Traccar's memory under a forward backlog.** One thread per pending forward; 801 seen in a soak | Measured | The tailer already carries backlogs; watch memory on the server; cap the retry backlog |
| 3 | **The forwarder writes one transaction per position** | 276 to 358 a second | Group several positions per call |
| 4 | **The live stream reads per connection** | By design; fine for tens of viewers | One read per client shared between its connections |
| 5 | **The token check reads the user row on every request** | One indexed read | Cache for a few seconds if it ever shows in a profile |
| 6 | **One server holds everything** | By design for the pilot | Database on its own server, then the gateway on its own |
| 7 | **A full replay of every tracker is serial per worker** | Two workers | More workers; replays are independent per tracker |
| 8 | **A backdated site derives every tracker of the client again, one after another** | Fine for tens of trackers | Derive only trackers that were near the site, or in parallel |
| 9 | **Disk** | Arithmetic above | Compression of chunks older than 30 days; retention per client plan |
| 10 | **No IMEI cache in the sink** | The registry is read on every call; there is no cache in `TelemetrySink` | A short-lived cache |

The most important reading of this table: **the application is not the first limit. The gateway is.** The sink stores thousands of records a second in batches; Traccar hands them over at about a hundred. That is acceptable for a pilot and for some hundreds of trucks, and it is the reason the own-gateway decision is scheduled for the end of the pilot.

### 13.5 The scale steps in the plan

Estimates, not quotes.

| Fleet | Change | Hosting estimate a month |
|---|---|---|
| Under 20 (pilot) | One 2-core, 4 GB server, everything in Docker Compose | About US$24 |
| About 100 | A standby server in Europe with a live database copy; proper alerting | US$40 |
| About 500 | The database on its own server; the gateway on its own small server | US$100 |
| About 2,000 | Two application instances with a shared message store; two gateways; a named part-time operations owner | US$191 |
| 5,000 to 10,000 | A dedicated database server; a dedicated operations person or managed services | US$357 to 473 |

### 13.6 What to measure before trusting any of this

Every rate in this guide came from Docker Desktop on a Windows laptop. Before the first paying client, measure on the real server: Traccar's storage rate and intake, the forwarder's throughput, the sink's throughput, memory in use at pilot load, the first PDF request (font lookup on a nearly fontless image), bytes per stored row and records per truck per day on a real tracker. `progress.md` section 9 is the table to fill in.

---

## 14. The future plan

### 14.1 Immediately

1. **Merge pull request 1** so the PDF report, the browser tests and the three new screens are in `main`. The owner's decision.
2. **Email delivery for alerts and scheduled reports.** Buildable now over plain SMTP and testable against a local mail catcher, without waiting for a provider to be chosen. The pieces are ready: the dispatcher already writes one row per happening with its audience, so delivery is a second reader of that table, and the PDF is drawn on the server so a scheduled email can attach it.
3. **Browser tests for the remaining screens** (trips, drivers, events, alerts, sites, reports), which needs the simulator driving trucks in the test stack.
4. **Small gaps:** an archived vehicle cannot be brought back; staff cannot archive a client's vehicle.

### 14.2 Waiting for the owner

| What | Why it is needed |
|---|---|
| A hosting account and server (X-9, O-3) | Phase 6 cannot finish without one |
| A domain with two names, one for the web app and one for trackers | Trackers are configured with a name, never a numeric address, so the server can move without touching a truck |
| Where the platform's alerts go (O-7) | Without a channel, alerts are only logged |
| Object storage for backups at a different provider, and an `age` key pair made on the owner's own machine (O-8) | A backup on the same provider as the server is not a backup |
| A map tile provider (O-5) | The public OpenStreetMap servers may not be used in production |
| An account at an uptime service | The application cannot report that its own server is down |
| An email service (O-10) | Scheduled reports and alerts by email |
| Whether to offer AI summaries, and to whom (O-9) | Needs an API account and a line in each client's agreement |
| Which trucks cross borders (O-6) | SIM choice and roaming cost |
| Whether immobilisation is ever wanted (O-4) | Default is no; nothing is built |

### 14.3 Waiting for hardware: the bench (Phase 5)

Needs one FMC150 and one FMC920, a data SIM in each, Teltonika Configurator on a Windows laptop, a flespi account, and the stack reachable from the mobile network on port 5027.

The bench session settles the open verification items:

- Each reading's number, unit and meaning for each model.
- The driver tag's byte order against the number printed on a real tag, and whether it is sent on every record or only on change.
- A two-hour offline test: the backlog must arrive complete and in order.
- Overspeed: reading 255 at start and end, and whether the FMC920 behaves like the FMC150.
- Whether a real tracker accepts a command without a line ending, and what its replies look like.
- The tracker's response timeout against delayed acknowledgement, so a backlog packet is never timed out and resent in a loop.
- 72 hours of measurements: bytes per row, records per day, megabytes of SIM data (the last from the SIM provider's portal, since the platform sees decoded records and not bytes on the air).

Then real recordings go into the scenario suite, and the reading dictionary is corrected from what was found.

### 14.4 External checks that are not code

Several take weeks and block buying hardware or going live: sorting pilot trucks by the data they need; checking each truck's make and model against Teltonika's supported-vehicle list; end-of-life dates and successors for both models; type approval with the telecoms regulator (POTRAZ); a written SIM quote and roaming trial; payment to the host from Zimbabwe and the withholding tax question; legal advice on the data protection licence, the data protection officer, the client processing agreement and the driver notice; declaring the hosting country as a cross-border transfer; customs classification. `progress.md` section 6 lists them as X-1 to X-13. None is done.

### 14.5 The pilot (Phase 7)

Install trackers with the saved profiles; create the pilot client, users, vehicles, drivers and tags; a first-week daily watch of offline trackers, quarantine, tailer misses and SIM data; tune the reporting profile; weekly review with the client; a pilot report.

**Exit criteria:** 30 consecutive days with no lost records; trips and overspeed events accepted by the client as matching reality on a sample they choose; measured SIM and server cost per truck known.

### 14.6 After the pilot (Phase 8), in order

1. **The gateway decision.** Build the own gateway (a Netty server on the `codec` module: acknowledge only after the database write, verify the checksum, keep raw packets) if a record was lost in a way Traccar explains, if Traccar's naming collisions block a needed reading, or if strict no-loss is contractually required. Validate it in shadow mode for a week first. Otherwise stay on Traccar. A hosted gateway (flespi) is the third option if remote device management is eating time.
2. **Encryption on the tracker link.**
3. **Database housekeeping:** compression, retention per client plan.
4. **Sites and notifications:** built, except delivery outside the application.
5. **Reports:** built on demand; scheduled delivery waits for email.
6. **Maintenance from engine hours and mileage; fuel analytics.**
7. **The scale steps** of section 13.5.

Also unbuilt and unscheduled: thresholds and quiet hours per alert rule, street addresses, invitations by email, more than one staff account and a second factor, billing, client self-signup.

---

## 15. What agents must know

Read this section before changing anything.

### 15.1 The rules of the project

1. **Read `progress.md` sections 1 to 3 before touching code.** They hold the decisions and contracts.
2. **Update `progress.md` as you work:** the work package's status, its result with a date, and a line in the change log. State plainly what was not verified.
3. **Never commit secrets.** They live in git-ignored `.env` files; commit `.env.example` only.
4. **Tenant safety is not optional.** A new table that holds client data gets a `tenant_id` column, a row-level security policy and a case in `CrossTenantTest`, in the same change.
5. **Never code against an unverified protocol detail without a test** that proves it against the pinned Traccar, the simulator or a real tracker.
6. **Commit, push and merge only when the owner asks**, each time.
7. **Build ahead.** The owner wants everything that needs no hardware, hosting or scope built before those arrive.
8. **Write plainly.** `progress.md` is written in plain declarative sentences with honest "not verified" notes. Keep that voice.

### 15.2 Things that will fail the build if forgotten

- **A new or removed endpoint** must be added to or removed from the reviewed list in `CrossTenantTest`. The test enumerates mappings by reflection.
- **A new table the client role can reach** must have a policy or sit behind a client-filtered view. `RowLevelSecurityTest` checks the catalogue.
- **A change to the engine** changes the scenario suite's expected files. Re-record them and read the diff.
- **A change to what Traccar emits** (an upgrade) breaks the golden capture test. Re-capture and re-run on every Traccar upgrade.

### 15.3 Recipes

**Add a client table.** Migration with `tenant_id`, composite foreign keys, a policy `tenant_id = app_current_tenant()`, grants to `ift_app`, an index starting with `tenant_id`. Add cases to `CrossTenantTest`.

**Add a hypertable.** Never grant it to `ift_app`. Create a `security_barrier` view filtered on `app_current_tenant()` and grant that instead.

**Add a client endpoint.** Read through `TenantDb`. Name the client filter in the SQL as well. Check the role in the controller. Add it to `CrossTenantTest`. Throw `ApiException` for errors so the answer is a clean message.

**Add a staff endpoint.** Use `SystemDb` explicitly; it bypasses row-level security, so the code is the only guard. Put it under `/platform/`. Add it to `CrossTenantTest`, where client roles must get 403.

**Change the engine.** Keep `Engine.fold` pure: no clock, no database, no network. If the state's shape or meaning changes, raise `EngineState.VERSION`. Re-record the scenarios and read the diff. Anything that depends on the clock (like `OFFLINE`) belongs outside the fold.

**Add a derived table.** Give rows a natural key and upsert on it, so ids survive a replay. Stamp rows with the run's `generation` and delete what a rewind no longer produces.

**Add a background job that reacts to changes.** Follow the pattern of reports and alerts: a trigger appends a small mark in the same transaction; the job takes marks with `FOR UPDATE SKIP LOCKED` and deletes them. Do not scan the source tables.

**Add a screen.** A folder under `src/features/`, loaded with `useLoad`, writing with `useAction`, built from `ModulePrimitives`. Add the page to `App.tsx` and the navigation in `Shell.tsx`. Look at it in a browser at desktop width and at 375 pixels. Add it to the browser tests.

**Add a database migration.** A new `V<n>__name.sql`; never edit one that has been applied. It runs as `ift_owner`.

**Upgrade Traccar or TimescaleDB.** Re-run `TraccarGatewayTest` and the golden capture; re-check chunk skipping on `tc_positions`; re-read the facts about commands recorded in the plan (V-18).

### 15.4 Traps, collected

| Trap | Where it bites |
|---|---|
| Hypertable chunks ignore row-level security | Any grant on a hypertable to the client role |
| Traccar turns its positions table into a hypertable and enables chunk skipping | The tailer silently reads nothing |
| Traccar acknowledges before storing unless told otherwise | Lost records on a Traccar restart |
| `database.saveOriginal=true` overflows a column | Traccar drops whole batches |
| Registering a tracker in Traccar with a model | Readings overwrite each other under one name |
| Traccar reports a command reply as a position | A vehicle shown at an old place at a new time |
| Traccar not in UTC | Every record stored twice, hours apart |
| Refresh tokens are single use | Any second refresh path signs users out |
| The sign-in limit is 10 a minute per address, per clock minute | Tests, scripts and demos that sign in often get 429 |
| The backend allows one browser origin | A frontend on another port gets 403 on sign-in |
| The global `svg` rule | Any chart or map layer shrinks to 18 pixels |
| The database image's connection limit under a memory cap | The application cannot connect |
| A record dated in the future | It froze the live row until real time caught up; the tolerance is now 10 minutes |
| A rewind that waits for quiet | A busy tracker was never processed; there is now a maximum wait |
| A test record dated "one second ago" | On a loaded machine it fell into a moment no assignment covered |
| Node ends a script that only waits on `fetch` with an abort timeout | The stack script keeps a timer running |
| Pre-aggregation is not automatically faster | The first report rollup was slower than the raw query |

### 15.5 Working on a development machine

- **Ports are settings, not constants.** If 8080 or 5432 is taken by something else, leave that something alone and move ours: `IFT_PG_PORT` for the database, `PORT` for the application, `VITE_DEV_API` for the frontend's proxy, and `TRACCAR_FORWARD_URL` so Traccar still reaches the application.
- **Never read or print the secrets in `deploy/.env`,** the administrator's password included. When a staff sign-in is needed for a browser check, use the throwaway browser-test stack, which has its own generated staff account, or ask the owner to sign in.
- `npm ci` can fail with a permission error on Windows while the Vite development server is running; stop the server first.
- A full `mvn verify` takes about 15 minutes, most of it in `TraccarGatewayTest`.
- Docker must be running for `mvn verify` and for the browser tests.
- Stop only the programs you started, and remove the browser-test stack when you are done (`npm run e2e:down`).

### 15.6 What not to do

- Do not reopen a decision in section 3.2 without the owner.
- Do not add a router, a state library, JPA or a message broker without a decision. Their absence is deliberate.
- Do not make any command that switches a tracker output sendable.
- Do not let anything leave the server to an AI provider beyond the report figures, and nothing at all while the three switches are off.
- Do not push to the `fourthpillar-base` remote.
- Do not present sample data as real. Every screen reads the API.
- Do not call something verified that was only built.

---

## 16. Glossary

| Term | Meaning |
|---|---|
| AVL ID | Teltonika's number for one reading (239 is ignition, 78 is the driver tag) |
| Backlog | Records a tracker stored while out of coverage and uploads later, oldest first |
| CAN bus | The truck's own data network, from which the FMC150 reads engine data |
| Canonical record | The one internal telemetry format every gateway adapter produces |
| Checkpoint | A saved copy of the engine's state, about once per hour of device time |
| Client | A company whose fleet is tracked; `tenant` in the code |
| Codec 8 Extended | The Teltonika wire format used by all trackers here |
| Device time | The tracker's own timestamp on a record; all ordering uses it |
| Feeder | A path that brings records into the sink: the forwarder (A) or the tailer (B) |
| Fold | The pure function that turns state and one position into new state and outputs |
| Frontier | The newest position a tracker's processing has reached |
| Generation | A counter stamped on derived rows by each run, used to delete what a rewind no longer produces |
| Hypertable | A TimescaleDB table split into time chunks |
| IMEI | A tracker's 15-digit identity |
| `ingest_seq` | The ever-increasing arrival number of a stored position |
| Natural key | The columns that identify a derived row by what it is, so its id survives a replay |
| Quarantine | Where refused records are kept for inspection |
| Rewind | Recomputing a tracker's derived data from an earlier checkpoint after a late position |
| Row-level security | PostgreSQL refusing rows whose client is not the transaction's client |
| Sink | The one place that stores positions, idempotently |
| Site | A client's named place on the map; `geofence` in the code |
| Staff | Intrafleettech's own users, role `PLATFORM_ADMIN` |
| Tailer | The job that reads Traccar's database to recover what the forwarder missed |
| Traccar | The open-source gateway that receives and decodes tracker data |

---

## 17. Where to find things

| To learn about | Read |
|---|---|
| Decisions, contracts, every work package and its result | `progress.md` (outside the repository, next to its folder) |
| Why the decisions were made | `reports/Teltonika fleet tracking platform research.md` and `research_notes/` (outside the repository) |
| The wire protocol in full | `research_notes/.../teltonika_devices_and_protocol.md`; `progress.md` Appendix A |
| Hosting options and costs | `research_notes/.../hosting_options_and_costs.md` |
| Zimbabwean connectivity and regulation | `research_notes/.../zimbabwe_connectivity_and_regulation.md` |
| Running the stack | `README.md` at the top of the repository |
| Operating a server: install, release, alerts, backup, restore, secrets, breach | `docs/runbook.md` |
| The bench session, step by step | `docs/bench-runbook.md` |
| Tracker configuration | `docs/device-profiles/README.md`; `progress.md` Appendix B |
| Traccar's settings and why | `deploy/traccar/traccar.xml`; `progress.md` Appendix C |
| Every tunable setting | `backend/app/src/main/resources/application.yml` |
| The schema | `backend/app/src/main/resources/db/migration/` |
| Database roles and grants | `deploy/postgres/initdb/010-ift.sh` |
| The engine | `.../processing/Engine.java`, `DeviceProcessor.java` |
| The sink | `.../ingest/TelemetrySink.java` |
| How clients are kept apart in code | `.../tenancy/`, `.../config/DataSourceConfig.java`, `CrossTenantTest`, `RowLevelSecurityTest` |
| The frontend's layout | `frontend/README.md` |
| The visual design language | `frontend.md` |
| What a report looks like | `samples/` (outside the repository) |
