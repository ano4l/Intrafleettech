import { useEffect, useMemo, useRef, useState } from 'react';
import type { ReportDay } from '../../api/types';
import { DataTable, Notice } from '../../components/ModulePrimitives';
import { formatIsoDay } from '../../lib/format';

export type Measure = 'distance' | 'trips' | 'events';

const MEASURES: Record<Measure, { title: string; unit: string; value: (day: ReportDay) => number }> = {
  distance: { title: 'Distance driven', unit: 'km', value: day => day.distanceM / 1_000 },
  trips: { title: 'Trips', unit: 'trips', value: day => day.trips },
  events: { title: 'Overspeeds and harsh driving', unit: 'events', value: day => day.overspeedCount + day.harshEvents },
};

type Bucket = { key: string; label: string; from: string; to: string; value: number; trips: number; vehicles: number };

/** One column per day; per week once the period is too long for a column a day to be readable. */
function buckets(days: ReportDay[], measure: Measure): { list: Bucket[]; weekly: boolean } {
  const weekly = days.length > 92;
  const span = weekly ? 7 : 1;
  const list: Bucket[] = [];
  for (let start = 0; start < days.length; start += span) {
    const part = days.slice(start, start + span);
    const first = part[0]!;
    const last = part[part.length - 1]!;
    list.push({
      key: first.day,
      label: weekly ? `${formatIsoDay(first.day)} – ${formatIsoDay(last.day, true)}` : formatIsoDay(first.day, true),
      from: first.day, to: last.day,
      value: part.reduce((sum, day) => sum + MEASURES[measure].value(day), 0),
      trips: part.reduce((sum, day) => sum + day.trips, 0),
      vehicles: Math.max(...part.map(day => day.vehiclesActive)),
    });
  }
  return { list, weekly };
}

/** Three or four round numbers from zero to just above the largest value. */
function ticks(max: number): number[] {
  if (max <= 0) return [0, 1];
  const rough = max / 3;
  const power = 10 ** Math.floor(Math.log10(rough));
  const step = [1, 2, 5, 10].map(m => m * power).find(candidate => candidate >= rough) ?? 10 * power;
  const whole = Math.max(step, Number.isInteger(max) && step < 1 ? 1 : step);
  const list: number[] = [];
  for (let value = 0; value < max + whole * 0.999; value += whole) list.push(Number(value.toPrecision(12)));
  return list;
}

const axisNumber = (value: number, compact: boolean) =>
  compact ? `${(value / 1_000).toLocaleString('en-GB', { maximumFractionDigits: 1 })}K` : value.toLocaleString('en-GB', { maximumFractionDigits: 1 });
const reading = (value: number, unit: string) =>
  `${value.toLocaleString('en-GB', { maximumFractionDigits: unit === 'km' ? (value < 100 ? 1 : 0) : 0 })} ${unit}`;

const HEIGHT = 244;
const MARGIN = { top: 24, right: 12, bottom: 26, left: 46 };

/**
 * The period day by day as columns: one measure at a time, on one axis. Hovering or arrowing through the columns
 * reads out each day; the same numbers are available as a table.
 */
export function DailyChart({ days, measure, asTable }: { days: ReportDay[]; measure: Measure; asTable: boolean }) {
  const host = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(720);
  const [active, setActive] = useState<number | null>(null);
  const { list, weekly } = useMemo(() => buckets(days, measure), [days, measure]);
  const spec = MEASURES[measure];

  useEffect(() => {
    if (!host.current) return;
    const observer = new ResizeObserver(entries => setWidth(Math.max(280, Math.round(entries[0]!.contentRect.width))));
    observer.observe(host.current);
    return () => observer.disconnect();
  }, [asTable]);
  useEffect(() => setActive(null), [days, measure]);

  const max = Math.max(0, ...list.map(bucket => bucket.value));
  if (max === 0) {
    return <Notice kind="empty" title={measure === 'events' ? 'No overspeeds or harsh driving in this period' : 'No driving in this period'}/>;
  }
  if (asTable) {
    return <DataTable label={`${spec.title} per ${weekly ? 'week' : 'day'}`} headers={[weekly ? 'Week' : 'Day', spec.title, 'Trips', 'Vehicles used']}
      rows={list.map(bucket => ({ id: bucket.key, cells: [bucket.label, reading(bucket.value, spec.unit), bucket.trips.toLocaleString('en-GB'), bucket.vehicles] }))}/>;
  }

  const scale = ticks(max);
  const top = scale[scale.length - 1]!;
  const compact = top >= 10_000;
  const innerWidth = width - MARGIN.left - MARGIN.right;
  const innerHeight = HEIGHT - MARGIN.top - MARGIN.bottom;
  const band = innerWidth / list.length;
  // Never fill the slot: a capped column with air around it, and at least 2 px of surface between neighbours.
  const bar = Math.max(1, Math.min(24, band - 2));
  const y = (value: number) => MARGIN.top + innerHeight - (value / top) * innerHeight;
  const baseline = MARGIN.top + innerHeight;
  const labelEvery = Math.max(1, Math.ceil(list.length / Math.max(2, Math.floor(innerWidth / 74))));
  const shown = active == null ? null : list[active] ?? null;
  const tipLeft = active == null ? 0 : Math.min(Math.max(MARGIN.left + band * (active + 0.5), 96), width - 96);

  const column = (bucket: Bucket, index: number) => {
    const x = MARGIN.left + band * index + (band - bar) / 2;
    const h = baseline - y(bucket.value);
    if (h <= 0) return null;
    const r = Math.min(4, bar / 2, h);
    // Rounded at the data end, square on the baseline.
    const d = `M${x},${baseline} V${baseline - h + r} Q${x},${baseline - h} ${x + r},${baseline - h} H${x + bar - r} Q${x + bar},${baseline - h} ${x + bar},${baseline - h + r} V${baseline} Z`;
    return <path key={bucket.key} d={d} className={index === active ? 'chart-bar active' : 'chart-bar'}/>;
  };

  const move = (step: number) => setActive(current => Math.min(list.length - 1, Math.max(0, (current ?? (step > 0 ? -1 : list.length)) + step)));

  return <div ref={host} className="chart" role="group" tabIndex={0}
    aria-label={`${spec.title} per ${weekly ? 'week' : 'day'}, ${list[0]!.label} to ${list[list.length - 1]!.label}. Use the arrow keys to read each column.`}
    onKeyDown={event => {
      if (event.key === 'ArrowRight') { event.preventDefault(); move(1); }
      if (event.key === 'ArrowLeft') { event.preventDefault(); move(-1); }
      if (event.key === 'Escape') setActive(null);
    }}
    onBlur={() => setActive(null)} onPointerLeave={() => setActive(null)}>
    <svg width={width} height={HEIGHT} style={{ width, height: HEIGHT }} viewBox={`0 0 ${width} ${HEIGHT}`} aria-hidden="true">
      {scale.map(value => <g key={value}>
        <line x1={MARGIN.left} x2={width - MARGIN.right} y1={y(value)} y2={y(value)} className={value === 0 ? 'chart-axis' : 'chart-grid'}/>
        <text x={MARGIN.left - 8} y={y(value)} dy="0.32em" textAnchor="end" className="chart-tick">{axisNumber(value, compact)}</text>
      </g>)}
      {list.map(column)}
      {list.map((bucket, index) => index % labelEvery === 0 && MARGIN.left + band * (index + 0.5) < width - 30
        ? <text key={bucket.key} x={MARGIN.left + band * (index + 0.5)} y={HEIGHT - 8} textAnchor="middle" className="chart-tick">{formatIsoDay(bucket.from)}</text>
        : null)}
      {/* The whole slot is the hit target, not only the painted column. */}
      {list.map((bucket, index) => <rect key={bucket.key} x={MARGIN.left + band * index} y={MARGIN.top} width={band} height={innerHeight}
        fill="transparent" onPointerEnter={() => setActive(index)} onPointerMove={() => setActive(index)}/>)}
    </svg>
    <span className="chart-unit">{spec.unit}</span>
    {shown && <div className="chart-tip" role="status" style={{ left: tipLeft }}>
      <b>{reading(shown.value, spec.unit)}</b>
      <span>{shown.label}</span>
      <small>{shown.trips.toLocaleString('en-GB')} trips · {shown.vehicles} {weekly ? 'vehicles on the busiest day' : 'vehicles used'}</small>
    </div>}
  </div>;
}

export const measureTitle = (measure: Measure) => MEASURES[measure].title;
