# Fourth Pillar

Fourth Pillar is a fleet-intelligence workspace that consumes vehicle telemetry from providers such as Netstar and turns it into operational tools for tracking, routes, maintenance, fuel, analytics, reporting, and predictive insights.

## Workspace

- `frontend/` — React + TypeScript operator interface.
- `backend/` — Java 21 + Spring Boot API scaffold.
- `frontend.md` — visual language, page anatomy, and frontend handoff notes.

## Run locally

Start the API:

```powershell
Set-Location backend
mvn spring-boot:run
```

Start the UI in another terminal:

```powershell
Set-Location frontend
npm install
npm run dev
```

The API runs on `http://localhost:8080`; Vite serves the UI on `http://localhost:5173`.

The frontend uses npm-bundled Leaflet with the standard no-key OpenStreetMap raster tile endpoint. No map environment variable is required, but an internet connection is needed at runtime for basemap tiles. Demo route geometry and vehicle positions are checked into the frontend and make no runtime routing or geocoding requests. The public OpenStreetMap tile service is suitable only for this low-traffic demonstration; production must use a contracted tile provider or self-hosted tiles under an appropriate usage policy.

## Verify

```powershell
Set-Location backend
mvn test

Set-Location ../frontend
npm run build
```

## Deploy the frontend to Vercel

The repository-root `vercel.json` installs and builds the Vite application from `frontend/`, publishes `frontend/dist`, and rewrites application routes to `index.html` so direct SPA URLs work.

Import the repository in Vercel with the repository root left unchanged. No frontend environment variables are required for the current fixture-backed control center. The Spring Boot service is a separate deployment boundary and is not bundled into the Vercel frontend deployment.
