import { useMemo, useState } from "react";
import { Navigation, Radio } from "lucide-react";
import {
  DataTable,
  MetricBand,
  ModuleHeader,
  Segments,
  StatusPill,
  WorkspacePanel,
} from "../../components/ModulePrimitives";
import { MapView } from "../../components/MapView";
import { vehicles } from "../../data/fleet";
import { demoRoutes } from "../maps/route-fixtures";
const missions = [
  {
    id: "RT-N3-0842",
    corridor: "N3",
    asset: "FP-2847",
    driver: "Thabo Mokoena",
    lane: "Johannesburg → Durban",
    progress: 68,
    variance: "+14 min",
    adherence: "96.2%",
    stops: "3 / 5",
    risk: "Watch",
  },
  {
    id: "RT-N1-0619",
    corridor: "N1",
    asset: "FP-1082",
    driver: "Lerato Khumalo",
    lane: "Polokwane → Pretoria",
    progress: 42,
    variance: "+04 min",
    adherence: "99.1%",
    stops: "1 / 4",
    risk: "Nominal",
  },
  {
    id: "RT-N2-0441",
    corridor: "Regional",
    asset: "FP-3391",
    driver: "Sipho Ndlovu",
    lane: "Durban → Richards Bay",
    progress: 74,
    variance: "+28 min",
    adherence: "88.4%",
    stops: "4 / 6",
    risk: "Critical",
  },
  {
    id: "RT-N4-0337",
    corridor: "N4",
    asset: "FP-1754",
    driver: "Kagiso Molefe",
    lane: "Pretoria → Mbombela",
    progress: 21,
    variance: "−02 min",
    adherence: "98.8%",
    stops: "1 / 5",
    risk: "Nominal",
  },
];
const corridors = [
  ["N3", "Constrained", "11 assets below baseline", "Congestion · Van Reenen"],
  ["N1", "Stable", "18 missions on plan", "Clear operating context"],
  ["N4", "Watch", "2 controlled deviations", "Roadworks · Belfast"],
  ["Regional", "Stable", "34 distribution runs", "Normal depot load"],
];
export function Routes() {
  const [mapLayer, setMapLayer] = useState("Missions");
  const [corridor, setCorridor] = useState("All");
  const visible = useMemo(
    () => missions.filter((m) => corridor === "All" || m.corridor === corridor),
    [corridor],
  );
  const [selected, setSelected] = useState(missions[0].id);
  const mission =
    visible.find((x) => x.id === selected) ?? visible[0] ?? missions[0];
  const chooseCorridor = (value: string) => {
    setCorridor(value);
    const next = missions.find((m) => value === "All" || m.corridor === value);
    if (next) setSelected(next.id);
  };
  return (
    <div className="content reveal module-page">
      <ModuleHeader
        eyebrow="DISPATCH CONTROL / CORRIDOR OPERATIONS"
        title="Route mission control"
        summary={`${visible.length} visible missions · ${corridor === "All" ? "national network" : corridor + " corridor"} · normalized operational context refreshed 09:40 SAST`}
      />
      <MetricBand
        items={[
          {
            label: "In progress",
            value: "64",
            unit: "routes",
            delta: "31 line-haul",
            target: "33 distribution",
            values: [48, 52, 59, 64],
          },
          {
            label: "On-time",
            value: "92.7",
            unit: "% missions",
            delta: "↓ 1.1 pp / 7d",
            target: "Target ≥ 95%",
            values: [96, 95, 94, 92.7],
            tone: "amber",
          },
          {
            label: "Deviations",
            value: "06",
            unit: "active",
            delta: "2 require action",
            target: "4 monitored",
            values: [21, 28, 34, 42],
            tone: "coral",
          },
          {
            label: "Avg delay",
            value: "11.8",
            unit: "minutes",
            delta: "N3 +17 min",
            target: "Target ≤ 8 min",
            values: [24, 30, 37, 48],
            tone: "coral",
          },
          {
            label: "Corridor risk",
            value: "02",
            unit: "elevated",
            delta: "N3 · N4",
            target: "Evidence current",
            values: [22, 29, 42, 38],
            tone: "amber",
          },
        ]}
      />
      <section className="route-layout">
        <WorkspacePanel
          className="route-network"
          eyebrow="ACTIVE CORRIDOR NETWORK"
          title={`${corridor === "All" ? "National" : corridor} dispatch position`}
          meta={`${mapLayer} layer · mission routes, adherence exceptions and depot hand-offs`}
          action={
            <Segments
              label="Map layer"
              items={["Missions", "Risk", "Depots"]}
              value={mapLayer}
              onChange={setMapLayer}
            />
          }
        >
          <div className="network-canvas">
            <MapView
              items={vehicles.filter((vehicle) =>
                visible.some((item) => item.asset === vehicle.id),
              )}
              layer={mapLayer}
              routeIds={demoRoutes
                .filter((route) => corridor === "All" || route.corridor === corridor)
                .map((route) => route.id)}
              selectedRouteId={demoRoutes.find((route) => route.tripId === mission.id)?.id}
            />
            <div className="map-context">
              <Radio /> {mapLayer} view ·{" "}
              {corridor === "All"
                ? "all normalized corridors"
                : corridor + " operational context"}{" "}
              · 18 sec latency
            </div>
          </div>
          <div className="period-context" aria-live="polite">
            Showing <b>{mapLayer}</b> for{" "}
            <b>{corridor === "All" ? "the national network" : corridor}</b>.
          </div>
        </WorkspacePanel>
        <WorkspacePanel
          eyebrow="CORRIDOR HEALTH"
          title="Operating conditions"
          meta="Select corridor · separate from map layer"
        >
          <div className="corridor-list">
            <button
              className={corridor === "All" ? "selected" : ""}
              onClick={() => chooseCorridor("All")}
            >
              <b>ALL</b>
              <span>
                National network<small>64 active missions</small>
              </span>
              <StatusPill tone="blue">Scope</StatusPill>
            </button>
            {corridors.map((c) => (
              <button
                key={c[0]}
                className={corridor === c[0] ? "selected" : ""}
                aria-pressed={corridor === c[0]}
                onClick={() => chooseCorridor(c[0])}
              >
                <b>{c[0]}</b>
                <span>
                  {c[2]}
                  <small>{c[3]}</small>
                </span>
                <StatusPill
                  tone={
                    c[1] === "Constrained"
                      ? "critical"
                      : c[1] === "Watch"
                        ? "warning"
                        : "healthy"
                  }
                >
                  {c[1]}
                </StatusPill>
              </button>
            ))}
          </div>
        </WorkspacePanel>
      </section>
      <section className="module-split">
        <WorkspacePanel
          className="module-primary"
          eyebrow="MISSION REGISTER"
          title="Routes and delivery commitments"
          meta={`${visible.length} missions in current corridor scope`}
        >
          <DataTable
            label="Active route missions"
            headers={[
              "Trip",
              "Asset / driver",
              "Origin → destination",
              "Progress",
              "ETA variance",
              "Adherence",
              "Stops",
              "Risk",
            ]}
            selected={selected}
            onSelect={setSelected}
            rows={visible.map((m) => ({
              id: m.id,
              risk: m.risk === "Critical",
              cells: [
                <b className="mono">{m.id}</b>,
                <span>
                  <b>{m.asset}</b>
                  <small>{m.driver}</small>
                </span>,
                m.lane,
                <span className="progress-cell">
                  <i style={{ width: `${m.progress}%` }} />
                  <b>{m.progress}%</b>
                </span>,
                <span className="mono">{m.variance}</span>,
                m.adherence,
                m.stops,
                <StatusPill
                  tone={
                    m.risk === "Critical"
                      ? "critical"
                      : m.risk === "Watch"
                        ? "warning"
                        : "healthy"
                  }
                >
                  {m.risk}
                </StatusPill>,
              ],
            }))}
          />
        </WorkspacePanel>
        <WorkspacePanel
          eyebrow="SELECTED MISSION"
          title={mission.id}
          meta={`${mission.asset} · ${mission.driver}`}
        >
          <div className="mission-summary">
            <b>{mission.lane}</b>
            <span>
              {mission.progress}% complete · ETA variance {mission.variance}
            </span>
          </div>
          <ol className="mission-timeline">
            <li className="done">
              <i />
              <b>Dispatch confirmed</b>
              <time>06:12</time>
              <small>Gate and seal confirmed</small>
            </li>
            <li className="done">
              <i />
              <b>First checkpoint</b>
              <time>08:04</time>
              <small>2 min ahead of plan</small>
            </li>
            <li className="active">
              <i />
              <b>{mission.corridor} corridor</b>
              <time>09:42</time>
              <small>Current evidence normalized to mission baseline</small>
            </li>
            <li>
              <i />
              <b>Destination commitment</b>
              <time>13:18 ETA</time>
              <small>Delivery window under monitoring</small>
            </li>
          </ol>
          <button
            className="secondary-button route-action"
            onClick={() => setMapLayer("Risk")}
          >
            <Navigation /> Focus route risk
          </button>
        </WorkspacePanel>
      </section>
    </div>
  );
}
