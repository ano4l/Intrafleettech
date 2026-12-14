# Intrafleettech frontend

React, TypeScript and Vite. Every screen reads the Spring Boot API; there is no sample data in the build.

```powershell
npm ci
npm run dev
npm run build
```

`npm run dev` passes `/api` on to `http://localhost:8080` (set `VITE_DEV_API` in `.env.development.local` for
another address). See the repository README for the other settings.

Browser tests (`npm run e2e:up`, `npm run e2e`, `npm run e2e:down`) are described in the repository README.

## Layout

- `src/api/` — the API client (sign-in, token refresh, the live stream reader) and the response types.
- `src/app/` — `App.tsx` (session gate and path-based routing) and `state.tsx` (session, loading and action hooks,
  the live fleet kept current by the stream).
- `src/components/` — the shell, the map, and the shared page pieces (headers, tables, dialogs, notices).
- `src/features/` — one folder per screen: `dashboard`, `fleet`, `vehicle`, `trips`, `drivers`, `events`, `alerts`,
  `sites`, `reports`, `users` for clients; `platform` (clients and trackers) for Intrafleettech staff; `auth` for
  sign-in and the dialog in which a user changes their own password (the key button beside "Sign out").
- `src/lib/format.ts` — times in Central Africa Time, distances, speeds, and the labels for statuses and events.
- `e2e/` — the browser tests and the script that starts their throwaway stack (`stack.mjs`).
- `src/styles.css` is the base design; `src/app.css` holds what was added for these screens.

## Paths

`/dashboard`, `/vehicles`, `/vehicles/{id}`, `/trips`, `/trips/{id}`, `/drivers`, `/events`, `/alerts`, `/sites`,
`/reports`, `/users` (administrators) for client users; `/clients`, `/clients/{id}`, `/devices`, `/devices/{id}`
for staff.

## Not in the pilot

Maintenance, fuel, analytics and the AI assistant are shown disabled in the navigation. Their sample-data screens
were removed from the build and can be recovered from git history (commit `794d58e`). Reports was on this list and
is a live screen now.
