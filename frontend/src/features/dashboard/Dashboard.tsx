import { useState } from "react";
import {
  ArrowUpRight,
  Layers3,
  RefreshCw,
  Route,
  SlidersHorizontal,
} from "lucide-react";
import type { Page } from "../../app/App";
import { vehicles } from "../../data/fleet";
import { MapView } from "../../components/MapView";
import { PanelHeader } from "../../components/Analytics";
import {
  CommandTools,
  DataHealth,
  ExceptionQueue,
  MetricInstrument,
  type ExceptionItem,
} from "../../components/ControlCenter";

const exceptions: ExceptionItem[] = [
  {
    severity: "critical",
    asset: "FP-3391",
    event: "Fuel range below route reserve",
    evidence:
      "54 km projected range · 86 km to approved fuel stop · confidence 96%",
    elapsed: "00:22",
    sla: "00:30",
    owner: "S. Ndlovu",
    state: "In progress",
  },
  {
    severity: "warning",
    asset: "FP-1082",
    event: "Geofence dwell exceeded",
    evidence:
      "Polokwane staging · 12 min above 20 min threshold · source Netstar",
    elapsed: "00:18",
    sla: "01:00",
    owner: "Unassigned",
    state: "Unassigned",
  },
  {
    severity: "advisory",
    asset: "FP-2847",
    event: "ETA variance increasing",
    evidence:
      "+14 min over baseline · congestion confirmed on N3 corridor · 91% confidence",
    elapsed: "00:09",
    sla: "02:00",
    owner: "T. Maseko",
    state: "Monitoring",
  },
];

function TrendChart() {
  return (
    <div
      className="trend-chart"
      role="img"
      aria-label="Seven day operating trend for utilization and target"
    >
      <div className="trend-axis">
        <span>90%</span>
        <span>80%</span>
        <span>70%</span>
        <span>60%</span>
      </div>
      <svg viewBox="0 0 700 170" preserveAspectRatio="none" aria-hidden="true">
        <g>
          {[20, 60, 100, 140].map((y) => (
            <line key={y} x1="0" y1={y} x2="700" y2={y} />
          ))}
        </g>
        <path className="trend-target" d="M0 60H700" />
        <path
          className="trend-area"
          d="M0 122 L110 111 L220 118 L330 88 L440 78 L550 72 L700 65 L700 170 L0 170 Z"
        />
        <path
          className="trend-line"
          d="M0 122 L110 111 L220 118 L330 88 L440 78 L550 72 L700 65"
        />
      </svg>
      <div className="trend-days">
        <span>05 AUG</span>
        <span>06 AUG</span>
        <span>07 AUG</span>
        <span>08 AUG</span>
        <span>09 AUG</span>
        <span>10 AUG</span>
        <span>11 AUG</span>
      </div>
    </div>
  );
}

export function Dashboard({
  onNavigate,
}: {
  onNavigate: (page: Page, id?: string) => void;
}) {
  const [period, setPeriod] = useState("Current shift");
  const [mapLayer, setMapLayer] = useState("Routes");
  return (
    <div className="content reveal control-dashboard">
      <section className="briefing-header">
        <div>
          <p className="eyebrow">FLEET OPERATIONS / NATIONAL OVERVIEW</p>
          <h1>National control desk</h1>
          <p>
            <b>Day shift · 06:00–18:00</b> · 188 registered assets across 6
            depots. Three exceptions require operator ownership.
          </p>
        </div>
        <CommandTools
          action={
            <button
              className="refresh-button"
              onClick={() => setPeriod("Current shift")}
            >
              <RefreshCw /> Refresh <span>09:42:18</span>
            </button>
          }
        />
      </section>
      <section
        className="instrument-band"
        aria-label="National fleet instrumentation"
      >
        <MetricInstrument
          label="Availability"
          value="97.8"
          unit="% fleet"
          delta="↑ 1.2 pp vs 7d"
          target="Target ≥ 96%"
          values={[91, 93, 95, 97.8]}
          tone="green"
        />
        <MetricInstrument
          label="In transit"
          value="128"
          unit="assets"
          delta="↑ 6 this shift"
          target="69.6% connected"
          values={[52, 61, 66, 69.6]}
        />
        <MetricInstrument
          label="Utilization"
          value="78.4"
          unit="% rolling 7d"
          delta="↑ 4.2 pp"
          target="Target ≥ 80%"
          values={[64, 70, 75, 78.4]}
        />
        <MetricInstrument
          label="Exceptions"
          value="07"
          unit="open"
          delta="3 action today"
          target="1 critical SLA"
          values={[88, 72, 54, 35]}
          tone="coral"
        />
        <MetricInstrument
          label="Telemetry"
          value="97.8"
          unit="% coverage"
          delta="184 / 188 live"
          target="Target ≥ 98%"
          values={[93, 95, 98, 97.8]}
          tone="amber"
        />
        <MetricInstrument
          label="Service risk"
          value="04"
          unit="14-day forecast"
          delta="↓ 2 vs prior"
          target="1 capacity conflict"
          values={[78, 65, 51, 32]}
          tone="amber"
        />
      </section>
      <section className="dashboard-grid control-grid">
        <article className="panel fleet-map">
          <PanelHeader
            eyebrow="LIVE SITUATIONAL MAP"
            title="National fleet position"
            meta="188 assets · road context indicative · positions normalized from 4 providers"
            action={
              <button
                className="text-button"
                onClick={() => onNavigate("vehicles")}
              >
                Open fleet grid <ArrowUpRight />
              </button>
            }
          />
          <div className="map-command-bar">
            <div className="map-scope">
              <span>VIEW</span>
              {["Routes", "Risk", "Depots"].map((layer) => (
                <button
                  key={layer}
                  className={mapLayer === layer ? "selected" : ""}
                  onClick={() => setMapLayer(layer)}
                >
                  {layer}
                </button>
              ))}
            </div>
            <span>
              <i className="route-live" /> Live route
            </span>
            <span>
              <i className="route-plan" /> Planned corridor
            </span>
            <span>
              <i className="geofence" /> Geofence
            </span>
            <button className="map-layers" onClick={() => setMapLayer("Risk")}>
              <Layers3 /> Layers
            </button>
          </div>
          <MapView
            items={vehicles}
            layer={mapLayer}
            onSelect={(id) => onNavigate("detail", id)}
          />
        </article>
        <aside className="operations-rail">
          <article className="panel pulse-status">
            <PanelHeader
              eyebrow="FLEET COMPOSITION"
              title="Current operating state"
              meta="As of 09:42:18 SAST"
              action={
                <button
                  className="icon-button"
                  aria-label="Operating state controls"
                >
                  <SlidersHorizontal />
                </button>
              }
            />
            <div className="donut-row">
              <div className="donut">
                <b>184</b>
                <span>reporting</span>
              </div>
              <div className="legend">
                <p>
                  <i className="blue" />
                  In transit <b>128</b>
                </p>
                <p>
                  <i className="green" />
                  Idle / ready <b>41</b>
                </p>
                <p>
                  <i className="amber" />
                  Attention <b>7</b>
                </p>
                <p>
                  <i className="gray" />
                  Service <b>8</b>
                </p>
              </div>
            </div>
            <div className="distribution">
              <i style={{ width: "69.6%" }} />
              <i style={{ width: "22.3%" }} />
              <i style={{ width: "3.8%" }} />
              <i style={{ width: "4.3%" }} />
            </div>
            <div className="axis">
              <span>0</span>
              <span>184 connected assets</span>
              <span>188 registered</span>
            </div>
          </article>
          <article className="panel ops-brief">
            <PanelHeader
              eyebrow="SHIFT BRIEF"
              title="Operational findings"
              meta="Explainable conditions · not automated decisions"
            />
            <div>
              <Route />
              <p>
                <b>N3 corridor variance</b>
                <span>
                  11 assets slowed 8–17 min. Evidence: live speed below 30-day
                  Tuesday baseline.
                </span>
                <small>
                  Confidence 94% · Suggested: protect Durban dock windows
                </small>
              </p>
            </div>
            <div>
              <Route />
              <p>
                <b>Western Cape capacity</b>
                <span>
                  Trailer utilization is 6.4 pp below target across 14
                  departures.
                </span>
                <small>
                  Confidence 89% · Suggested: review consolidation plan
                </small>
              </p>
            </div>
          </article>
        </aside>
      </section>
      <section className="exception-zone panel">
        <PanelHeader
          eyebrow="EXCEPTION-FIRST WORK QUEUE"
          title="Incidents requiring control-room action"
          meta="Ranked by severity, SLA exposure and downstream route impact"
          action={
            <button
              className="text-button"
              onClick={() => onNavigate("vehicles")}
            >
              View all 7
            </button>
          }
        />
        <ExceptionQueue
          items={exceptions}
          onOpen={(id) => onNavigate("detail", id)}
        />
      </section>
      <section className="analysis-band">
        <article className="panel">
          <PanelHeader
            eyebrow="OPERATING TREND · 7 DAYS"
            title="Utilization against national target"
            meta="Daily weighted average · target 80%"
            action={
              <div className="range">
                {["Current shift", "7 days", "30 days"].map((item) => (
                  <button
                    key={item}
                    className={period === item ? "selected" : ""}
                    onClick={() => setPeriod(item)}
                  >
                    {item}
                  </button>
                ))}
              </div>
            }
          />
          <TrendChart />
          <div className="chart-legend">
            <span>
              <i /> Utilization
            </span>
            <span>
              <i className="target-line" /> 80% target
            </span>
            <b>78.4% current · 1.6 pp gap</b>
          </div>
        </article>
        <article className="panel depot-status">
          <PanelHeader
            eyebrow="REGIONAL READINESS"
            title="Depot operating position"
            meta="Availability / outbound load"
          />
          {[
            ["Gauteng", "98.6%", "42 / 48"],
            ["KwaZulu-Natal", "97.1%", "28 / 32"],
            ["Western Cape", "96.8%", "21 / 27"],
            ["Limpopo", "98.2%", "17 / 19"],
          ].map(([name, health, load]) => (
            <div key={name}>
              <b>{name}</b>
              <span>{health}</span>
              <i>
                <i style={{ width: health }} />
              </i>
              <small>{load} routes</small>
            </div>
          ))}
        </article>
      </section>
      <DataHealth />
    </div>
  );
}
