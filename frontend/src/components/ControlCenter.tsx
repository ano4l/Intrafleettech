import { Activity, Clock3, Signal, TriangleAlert, Truck } from 'lucide-react';
import type { ReactNode } from 'react';
import { useLive, useNow } from '../app/state';
import { ZONE_LABEL, formatClock, formatDay } from '../lib/format';

/** The dark strip above every screen: stream state, trackers reporting, events waiting, and the clock in CAT. */
export function StatusStrip({ staff = false }: { staff?: boolean }) {
  const live = useLive();
  const now = useNow(1_000);
  const summary = live.summary;
  const reporting = summary ? summary.withTracker - summary.offline - summary.noData : null;
  const state = staff ? 'STAFF' : live.stream === 'live' ? 'LIVE' : live.stream === 'retrying' ? 'RECONNECTING' : 'CONNECTING';
  return <section className="status-strip" aria-label="Fleet status">
    <div className="status-strip-label"><Activity/><b>{staff ? 'PLATFORM' : 'FLEET'}</b><span className={state === 'LIVE' || staff ? 'state-normal' : 'state-warn'}>{state}</span></div>
    {staff ? <><div/><div/><div/><div/></> : <>
      <div><Signal/><span>Trackers reporting</span><b>{reporting == null ? '…' : `${reporting} / ${summary!.withTracker}`}</b></div>
      <div><Truck/><span>Moving now</span><b>{summary ? summary.moving : '…'}</b></div>
      <div><TriangleAlert/><span>Events to acknowledge</span><b className={summary && summary.unacknowledgedEvents > 0 ? 'status-risk' : ''}>{summary ? summary.unacknowledgedEvents : '…'}</b></div>
      <div><Signal/><span>Offline</span><b className={summary && summary.offline > 0 ? 'status-risk' : ''}>{summary ? summary.offline : '…'}</b></div>
    </>}
    <time><Clock3/><span>{formatDay(new Date(now)).toUpperCase()}</span><b>{formatClock(new Date(now))} {ZONE_LABEL}</b></time>
  </section>;
}

export type InstrumentTone = 'blue' | 'green' | 'amber' | 'coral';

/** One headline number with its unit and a line of context. Nothing is shown that the backend does not supply. */
export function Figure({ label, value, unit, note, tone = 'blue', onClick }: {
  label: string; value: ReactNode; unit?: string; note?: ReactNode; tone?: InstrumentTone; onClick?: () => void;
}) {
  const body = <>
    <header><span>{label}</span></header>
    <div className="instrument-reading"><b>{value}</b>{unit && <small>{unit}</small>}</div>
    <footer><span>{note}</span></footer>
  </>;
  return onClick
    ? <button className={`instrument figure tone-${tone}`} onClick={onClick}>{body}</button>
    : <article className={`instrument figure tone-${tone}`}>{body}</article>;
}

export function FigureBand({ label, children }: { label: string; children: ReactNode }) {
  return <section className="instrument-band figure-band" aria-label={label}>{children}</section>;
}
