# Fourth Pillar frontend system

> **Status (2026-12-10).** This document describes the visual language Intrafleettech inherited from the Fourth
> Pillar design: tokens, type, spacing, panels, tables and map styling still apply. The product sections below
> describe the original sample-data screens; the screens that exist now (live fleet, trips, drivers, events, users,
> clients, trackers) and the file layout are listed in `frontend/README.md`. Maintenance, fuel, analytics, reports
> and AI insights are not part of the pilot.

## Product boundary

Fourth Pillar is the fleet intelligence and operations layer. Netstar, or an equivalent telematics provider, supplies vehicle and location telemetry; Fourth Pillar interprets it to coordinate vehicles, drivers, routes, maintenance, fuel exposure, reports, and predictive conditions. The interface does not imply that Fourth Pillar manufactures tracking hardware.

## Unified light-mode direction

The frontend uses one analytical system across the command center, fleet directory, and vehicle workspace. The Gatra reference remains visible in the calm navigation rail, pale daylight canvas, structured white work surfaces, and prominent maps. The individual-truck reference remains visible in the selected vehicle composition, tracked load, route timeline, and telemetry density.

Cobalt is the persistent product and analytical accent. Coral is a semantic operational layer inside that cobalt system, reserved for a currently tracked route, genuine exception, risk condition, or destructive/high-attention action. The vehicle workspace never replaces the product theme with coral.

The “live intelligence layer” is expressed through visible observation times, provider/source labels, telemetry confidence, route-adherence context, operational targets, trend periods, actual-versus-planned route overlays, and exception prioritization. These annotations are part of the information hierarchy, not decorative AI claims.

## Architecture and reusable components

- `src/components/Shell.tsx` owns the desktop sidebar, mobile drawer, sticky workspace header, breadcrumbs, global search, data freshness, notification surface, and operator context.
- `src/components/Analytics.tsx` provides status badges, compact KPI cards, responsive sparklines, panel headers, and source-confidence labels.
- `src/components/MapView.tsx` owns the shared Leaflet lifecycle, responsive fitting, accessible vehicle markers, operational SVG layers, loading/error states, attribution, and OpenStreetMap tile connection.
- `src/features/maps/route-fixtures.ts` owns five deterministic South African route fixtures, checkpoints, progress-derived positions, and the Durban exception deviation.
- `src/features/dashboard/Dashboard.tsx` owns the command center and its performance, map, pulse, exception, action, and maintenance sections.
- `src/features/fleet/FleetView.tsx` owns fleet summary metrics, search, reachable status filters, populated/empty states, and per-vehicle navigation.
- `src/features/vehicle/VehicleDetail.tsx` owns selected-asset context, tabs, load, summary, telemetry, route confidence, timeline, events, and secondary module states.
- `src/data/fleet.ts` remains the typed fixture boundary until the API client replaces it.

## Design tokens

| Role | Token | Value |
|---|---|---|
| Canvas | `--canvas` | `#f4f6f9` |
| Navigation | `--nav` | `#f0f3f8` |
| Primary surface | `--panel` | `#ffffff` |
| Primary ink | `--ink` | `#172033` |
| Secondary ink | `--muted` | `#667085` |
| Divider | `--line` | `#dce2ea` |
| Fleet intelligence | `--blue` | `#244fc7` |
| Operational focus | `--coral` | `#d95467` |
| Healthy/live | `--green` | `#16865b` |
| Attention | `--amber` | `#b7790b` |
| Panel radius | `--radius` | `8px` |

Typography is fully self-hosted through npm font packages, so no remote font request is required. Manrope Variable is the primary interface family, with Aptos and Segoe UI as resilient platform fallbacks. IBM Plex Mono is bundled at 400, 500, and 600 for operational times, registrations, telemetry, percentages, route codes, status-spine readings, and tabular values. Body copy remains Manrope. Major headings use calm 620–650 weights with tightened tracking; navigation and controls sit around 560–680; refined uppercase micro-labels use controlled tracking rather than reduced contrast. Tabular numerals and a slashed zero support rapid scanning without turning the entire interface into a mono system.

Panels use crisp borders, restrained one-pixel separation, and modest radii. The final material system distinguishes `--line-soft` for row dividers, `--line` for components, and `--line-strong` for structural edges and floating chrome. White work surfaces sit on a cool `#f3f5f8` canvas; the navigation rail uses a slightly deeper cool plane. The core radius scale is 4px for badges and micro-controls, 6px for inputs and buttons, and 8px for primary panels. Shadows are reserved for sticky or overlay surfaces: `--shadow-float` for map tools and `--shadow-overlay` for notification surfaces. Standard content panels rely on borders and subtle inner highlights instead of elevation.

## Interaction rules

- Dashboard period controls maintain a visible selected state.
- Global search opens the fleet directory on Enter and carries the query into its filter.
- Fleet search and status filters update the collection immediately and provide a clearable empty state.
- Every fleet row, alert, map marker, and action-queue item opens its own vehicle identifier. Vehicle details derive coherent values from the selected fixture when a dedicated API payload is not yet available.
- Vehicle tabs expose populated analytical handoff states for telemetry, maintenance, and documents.
- Leaflet zoom controls are functional and meet the 44px touch target. Vehicle markers and custom controls have accessible names.
- Unavailable modules and services are explicitly disabled and labelled rather than presented as deceptive inert actions.
- Color is always paired with text, a label, or geometry. Visible focus rings support keyboard users.

## Responsive behavior

- At desktop widths, a 264px contained sidebar and sticky 72px workspace header create a stable analytical frame.
- At tablet widths, dashboard and detail columns stack selectively; fleet filters remain visible and horizontally safe; the map remains prominent.
- Below 780px, the sidebar becomes an off-canvas drawer with a dismissible scrim. Search moves into the fleet page while status filters remain touch reachable.
- At 375px, KPI and fleet summary blocks use two columns, tables scroll horizontally without compressing their fields, detail actions simplify, tabs remain reachable, and map legends shed only secondary metadata.
- `prefers-reduced-motion` disables reveal, drawer, map-scale, and hover transitions.

## Spring Boot API handoff

Keep the existing backend contract compatible. Replace `src/data/fleet.ts` imports with a typed API client while retaining the exported `Vehicle` shape. Recommended endpoints remain:

- `GET /api/fleet/summary` — KPI counts, trends, targets, utilization, and connection health.
- `GET /api/vehicles?status=&query=` — searchable vehicle collection.
- `GET /api/vehicles/{id}` — identity, driver, assignment, cargo, service state, and confidence.
- `GET /api/vehicles/{id}/telemetry` — location, speed, fuel, engine, battery, observation time, and provider quality.
- `GET /api/vehicles/{id}/route` — actual and planned geometry, stops, ETA, adherence, variance, and progress.
- `GET /api/alerts` and `GET /api/maintenance/upcoming` — prioritized operational queues.

Every response should include `observedAt`, source/provider health, and a confidence or quality value where interpretation occurs. Fleet snapshots can use polling or server-sent events. Focused vehicle telemetry can use server-sent events or WebSocket delivery. Stale or partial observations must be surfaced explicitly rather than silently displayed as live.

## Enterprise control-center hierarchy

The light-mode system now behaves as a national logistics command desk rather than a greeting-led dashboard. Its persistent operational state spine has two levels:

1. `StatusStrip` remains visible above every workspace and reports operating state, telemetry coverage, open incidents, data latency, platform health, and the authoritative SAST clock.
2. The command header provides national breadcrumbs, global asset/driver/route search, stream freshness, and the exception notification surface. Page headers add functional region and shift selectors at the point where operating scope changes.

Dashboard hierarchy is briefing → instrumentation → situational map → exception queue → operating trend → data health. The map remains the dominant surface; exception ownership, SLA exposure, source confidence, planned/live route distinction, and regional readiness are deliberately visible without opening a second view.

## Density and status semantics

- Working surfaces are ruled planes with 4–8px radii. Shadow is reserved for the navigation overlay, notification surface, and map controls.
- Instrument metrics always include a unit or period, delta, target/threshold, and compact position rule. Tabular numerals are used for telemetry and timing.
- Cobalt means system/navigation/intelligence; coral means tracked route or urgent exception; emerald means healthy/confirmed; amber means warning or threshold risk. Color is always paired with text.
- Metadata has a readable minimum and dense rows use two-line hierarchy rather than shrinking critical context.
- Exception rows contain severity, asset/event, evidence and confidence, elapsed/SLA, owner, and action state. Explainable findings show the observed condition, evidence, confidence, and suggested human action.

## Control-center component anatomy

- `ControlCenter.tsx` provides `StatusStrip`, `CommandTools`, `MetricInstrument`, `ExceptionQueue`, and `DataHealth`.
- `Shell.tsx` owns the persistent status spine and global command controls.
- `Dashboard.tsx` composes six instrumentation channels, scoped map layers, operating composition, explainable findings, SLA queue, truthful trend axes/target, depot readiness, and system health.
- `FleetView.tsx` is an operational grid with functional asset/risk sorting, status/search filtering, sticky headers, last telemetry, route adherence, utilization, exception risk, and a mobile scroll cue.
- `VehicleDetail.tsx` is an asset command workspace with mission identity, driver/source confidence, six-channel telemetry band, planned/live route context, last-known position, ETA variance, controlled stops, and an acknowledgeable event state.

## Responsive production behavior

At control-room widths the full status spine, six-channel instrumentation band, map/rail split, and dense fleet grid are visible. At tablet widths instrumentation reduces to three columns, map and analytical rails stack, and command tools remain horizontally reachable. At mobile widths the state spine collapses to the essential platform state, metrics use two columns, filters move behind an explicit functional button, the fleet grid presents a swipe cue, asset metadata wraps into a structured two-column block, and all map/status bands remain horizontally safe. Keyboard focus and reduced-motion rules remain global.

## Final premium styling system

- **Type roles:** Manrope Variable owns interface copy, headings, navigation, controls, and analytical explanations. IBM Plex Mono is deliberately limited to machine-originated or scan-critical values. Font files are bundled by Vite from `@fontsource-variable/manrope` and `@fontsource/ibm-plex-mono`; no CDN or runtime font fetch is used.
- **Numeric treatment:** telemetry, status-spine readings, registrations, timestamps, targets, percentages, route metadata, and fleet-grid measurements use tabular numerals. IBM Plex Mono uses 400 for neutral readings, 500 for primary readouts, and 600 only where operational emphasis is necessary.
- **Surface hierarchy:** canvas, navigation, working planes, overlays, and controls use close but explicit cool tonal steps. Standard panels remain flat ruled planes; elevation belongs only to floating map chrome, notifications, and sticky command surfaces.
- **Border hierarchy:** `--line-soft` separates dense rows, `--line` defines components, and `--line-strong` anchors structural edges and floating controls. Inner white highlights add material clarity without glass effects.
- **Geometry:** 4px badges, 6px controls, and 8px panels keep the interface crisp and enterprise-oriented. Large pill geometry is reserved for statuses that semantically require it.
- **Interaction polish:** primary actions use a restrained cobalt face with pressed depth, secondary actions use a quiet white-to-cool surface, and utility actions remain visually light. Hover, active, selected, disabled, and focus-visible states are distinct. Keyboard focus uses a two-pixel cobalt ring with a low-opacity outer halo.
- **Motion:** transitions are limited to color, border, and shadow changes over roughly 140ms. The existing `prefers-reduced-motion` path disables these refinements alongside the existing drawer, map, and reveal motion.

## Additional API integration needs

Production payloads should add an operational snapshot identifier, shift and region scope, incident owner/SLA/acknowledgement fields, risk score with evidence, route corridor adherence, ETA baseline and variance, GPS/CAN source health, depot readiness, and service-level data latency. Acknowledgement mutations should use an idempotent incident endpoint and return actor plus `acknowledgedAt`; selectors should be backed by server-side scope parameters. Until those endpoints exist, the typed fixture boundary and existing Spring Boot contract remain unchanged.

## Complete application routes

The application uses a small History API router in `src/app/App.tsx`. Every primary navigation item has a direct-load-safe route, shell breadcrumb, active state, and mobile-drawer entry:

| Route | Module responsibility | Fixture-to-API boundary |
|---|---|---|
| `/dashboard` | National operating state, map, exceptions and shift brief | Fleet snapshot, alert and regional readiness endpoints |
| `/vehicles` | Searchable connected-asset operating grid | `GET /api/vehicles` with server-side query, status and sort |
| `/vehicles/:vehicleId` | Selected asset, telemetry, route and event command workspace | Vehicle, telemetry, route and alert-detail endpoints |
| `/drivers` | Driver safety roster, compliance, duty hours and coaching | Driver roster, duty, document and safety-event services |
| `/routes` | Corridor network, active missions, ETA variance and timeline | Mission, stop, corridor-context and adherence services |
| `/maintenance` | Workshop load plan, work orders, parts and predictive evidence | Work-order, bay capacity, inventory and asset-health services |
| `/fuel` | Diesel consumption, cost, event ledger and anomalies | Fuel transaction, tank, odometer and efficiency services |
| `/analytics` | Comparative fleet, depot, corridor and class analysis | Governed analytical aggregates with baseline and target metadata |
| `/reports` | Report catalog, schedules and execution history | Report definition, generate, job-status and delivery-log services |
| `/insights` | Explainable predictive findings, evidence and human decisions | Finding, model-health, acknowledge, assign and dismiss services |

Each new feature owns its screen and local interaction state under `src/features/<module>/`. Shared instrumentation, semantic data tables, line plots, status treatments, selectors and selected-detail anatomy live in `src/components/ModulePrimitives.tsx`. Local fixtures are currently colocated with their feature to keep their future API replacement explicit; they must move behind feature-scoped clients rather than into a global monolithic store.

## Module interaction and state contract

- Drivers supports text and state filtering, deterministic row selection, compliance detail, event history, and coaching assignment.
- Routes supports mission-layer selection, corridor selection, mission detail, progress, planned stops and contextual risk.
- Maintenance supports planning periods, severity filters, work-order selection, predictive evidence and queue prioritization.
- Fuel supports period and exception filtering, a governed event ledger, efficiency comparison and local review transitions.
- Analytics supports period and segmentation controls plus evidence-led navigation into the relevant operational module.
- Reports supports catalog search/category filtering, definition selection, disabled-in-progress generation, and session-local execution history.
- AI insights supports category filtering, selected evidence, acknowledgement, assignment and dismissal with visible state changes.

## Deployment-safe SPA routing

Vercel must rewrite non-file requests to the frontend `index.html` so refreshing `/drivers`, `/reports`, `/insights`, or `/vehicles/FP-2847` does not return a platform 404. The deployment configuration should build from the repository's `frontend` directory with `npm run build`, publish `frontend/dist`, and include a catch-all rewrite to `/index.html`. Static asset requests remain fingerprinted and should receive long-lived immutable caching; `index.html` should be revalidated. No backend URL is embedded in the module fixtures. When APIs are connected, use a deployment environment variable such as `VITE_API_BASE_URL` and keep server credentials out of the client bundle.

The 11 August 2026 production verification compiled 1,817 modules successfully with `tsc -b && vite build`. The generated bundle includes Leaflet plus self-hosted Manrope Variable and IBM Plex Mono assets; only OpenStreetMap raster tiles are fetched externally at runtime.

## Real map architecture and no-key boundary

The dashboard, Routes module, and vehicle command workspace share the npm-installed `leaflet` engine in `src/components/MapView.tsx`. Leaflet and its control CSS are bundled by Vite; they are not loaded from a CDN. The only external browser-time map dependency is the no-key OpenStreetMap raster endpoint at `https://tile.openstreetmap.org/{z}/{x}/{y}.png`. No Mapbox token, Google key, environment variable, runtime geocoder, or runtime directions request is used.

`src/features/maps/route-fixtures.ts` is the source-owned demonstration boundary. It checks in deterministic geometry for City Deep–Durban (N3), Johannesburg–Pretoria (N1), Pretoria–Polokwane (N1), Pretoria–Mbombela (N4), and a Durban regional loop. The fixture contains trip/vehicle mappings, corridor metadata, planned distance and duration, adherence/risk, checkpoints, progress-derived positions, and an explicit exception deviation. Geometry is credible demo data, not live telemetry or a navigation instruction.

The map publishes independent Leaflet SVG planned, completed/live, deviation, checkpoint, and vehicle-marker layers. Dashboard Routes/Risk/Depots controls change layer visibility. Route corridor controls filter and fit the geographic scope; mission selection focuses the selected trip. Vehicle detail fits the selected asset route and preserves planned-versus-completed context. OpenStreetMap attribution remains visible through Leaflet's attribution control.

If raster tiles do not load within 11 seconds, the panel retains its surrounding operational context and shows an explicit diagnostic fallback. A network connection is required for basemap tiles, but the application shell, fixture data, tables, telemetry, and route detail remain locally bundled. Reduced-motion preferences disable map fitting animation.

The public OpenStreetMap tile endpoint is for this low-traffic demonstration only and must not be treated as a production CDN. For production, retain the shared map component but use a contracted Leaflet-compatible tile provider or self-host tiles under an appropriate usage policy. Replace `route-fixtures.ts` behind a typed routes client that supplies server-owned planned geometry, telemetry positions, stops, and deviations. Keep browser-visible tile credentials domain-restricted; server-only routing/provider secrets must never enter a `VITE_` variable. Continue to preserve the tile provider's and OpenStreetMap's required attribution.
