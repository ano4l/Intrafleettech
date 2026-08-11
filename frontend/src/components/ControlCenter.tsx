import { Activity, Check, Clock3, Database, Radio, ShieldCheck, Signal, TriangleAlert } from 'lucide-react';
import type { ReactNode } from 'react';

export function StatusStrip() {
  return <section className="status-strip" aria-label="Platform operational status">
    <div className="status-strip-label"><Activity/><b>OPS STATE</b><span className="state-normal">NORMAL</span></div>
    <div><Signal/><span>Telemetry</span><b>184 / 188</b><small>97.8%</small></div>
    <div><TriangleAlert/><span>Open incidents</span><b className="status-risk">3</b><small>1 critical</small></div>
    <div><Database/><span>Data latency</span><b>18 sec</b><small>within SLA</small></div>
    <div><ShieldCheck/><span>Platform</span><b>Healthy</b><small>all services</small></div>
    <time><Clock3/><span>11 AUG 2026</span><b>09:42:18 SAST</b></time>
  </section>;
}

export function CommandTools({ action }: { action?: ReactNode }) {
  return <div className="command-tools" aria-label="Operational scope controls">
    <label><span>REGION</span><select aria-label="Region"><option>South Africa · National</option><option>Gauteng</option><option>KwaZulu-Natal</option><option>Western Cape</option></select></label>
    <label><span>SHIFT</span><select aria-label="Shift"><option>Day shift · 06:00–18:00</option><option>Night shift · 18:00–06:00</option></select></label>
    {action}
  </div>;
}

export type InstrumentTone = 'blue' | 'green' | 'amber' | 'coral';
export function MetricInstrument({ label, value, unit, delta, target, tone = 'blue', values }: { label: string; value: string; unit: string; delta: string; target: string; tone?: InstrumentTone; values: number[] }) {
  const width = Math.max(10, Math.min(100, values.at(-1) ?? 0));
  return <article className={`instrument tone-${tone}`}>
    <header><span>{label}</span><i/><em>LIVE</em></header>
    <div className="instrument-reading"><b>{value}</b><small>{unit}</small></div>
    <div className="instrument-rule"><i style={{width: `${width}%`}}/><span style={{left: '80%'}}/></div>
    <footer><span>{delta}</span><b>{target}</b></footer>
  </article>;
}

export type ExceptionItem = { severity: 'critical' | 'warning' | 'advisory'; asset: string; event: string; evidence: string; elapsed: string; sla: string; owner: string; state: string };
export function ExceptionQueue({ items, onOpen }: { items: ExceptionItem[]; onOpen: (id: string) => void }) {
  return <div className="exception-queue" role="list" aria-label="Operational exception queue">
    {items.map(item => <button key={`${item.asset}-${item.event}`} role="listitem" onClick={() => onOpen(item.asset)}>
      <span className={`severity severity-${item.severity}`}>{item.severity}</span>
      <span className="exception-main"><b>{item.asset} · {item.event}</b><small>{item.evidence}</small></span>
      <span><small>ELAPSED / SLA</small><b className="mono">{item.elapsed} / {item.sla}</b></span>
      <span><small>OWNER</small><b>{item.owner}</b></span>
      <span className={`exception-state ${item.state === 'Unassigned' ? 'unassigned' : ''}`}>{item.state}</span>
    </button>)}
  </div>;
}

export function DataHealth() {
  return <footer className="data-health" aria-label="System and data health">
    <b><Radio/> SYSTEM &amp; DATA HEALTH</b>
    <span><Check/> Netstar stream <strong>Healthy</strong></span>
    <span><Check/> Route engine <strong>Healthy</strong></span>
    <span><Check/> Driver sync <strong>09:41:52</strong></span>
    <span><TriangleAlert/> 4 delayed sources <strong>under review</strong></span>
    <time>Snapshot ID FP-NAT-260811-0942</time>
  </footer>;
}
