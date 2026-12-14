import { useEffect, useState } from 'react';
import { Download, FileText, Sparkles } from 'lucide-react';
import { api, download, query } from '../../api/client';
import type { Insight, InsightStatus, ReportOverview, ReportTotals } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLoad, useSession } from '../../app/state';
import { Figure, FigureBand } from '../../components/ControlCenter';
import { DataTable, ErrorLine, Field, Loaded, Notice, PageHeader, Segments, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { SITE_LABEL, ZONE_LABEL, count, formatDateTime, formatDuration, formatHours, formatIsoDay, formatKm, localDay } from '../../lib/format';
import { DailyChart, measureTitle, type Measure } from './DailyChart';

type Preset = '7' | '30' | '90' | '365' | 'custom';
type Table = 'vehicles' | 'drivers' | 'days' | 'sites' | 'trips';

const daysAgo = (days: number) => localDay(new Date(Date.now() - days * 86_400_000));

/** "up 12% on the 30 days before": the change in words, so it does not rest on an arrow or a colour. */
function change(now: number, before: number, span: string): string {
  if (before === 0) return now === 0 ? `as in the ${span} before` : `nothing in the ${span} before`;
  const percent = Math.round(((now - before) / before) * 100);
  if (percent === 0) return `as in the ${span} before`;
  return `${percent > 0 ? 'up' : 'down'} ${Math.abs(percent).toLocaleString('en-GB')}% on the ${span} before`;
}

const harsh = (row: { harshAcceleration: number; harshBraking: number; harshCornering: number }) =>
  row.harshAcceleration + row.harshBraking + row.harshCornering;
const driving = (totals: Pick<ReportTotals, 'durationS' | 'idleS'>) => Math.max(0, totals.durationS - totals.idleS);

/**
 * Reports: what the fleet did in a period, compared with the period before. Every figure comes from one request,
 * which reads days already added up on the server, so a year opens as quickly as a week.
 */
export function Reports({ onNavigate }: { onNavigate: Navigate }) {
  const user = useSession().user!;
  const today = localDay();
  const [preset, setPreset] = useState<Preset>('30');
  const [customFrom, setCustomFrom] = useState(daysAgo(29));
  const [customTo, setCustomTo] = useState(today);
  const [measure, setMeasure] = useState<Measure>('distance');
  const [asTable, setAsTable] = useState(false);
  const from = preset === 'custom' ? customFrom : daysAgo(Number(preset) - 1);
  const to = preset === 'custom' ? customTo : today;
  const valid = from <= to;
  const overview = useLoad(
    () => (valid ? api.get<ReportOverview>(`/reports/overview${query({ from, to })}`) : Promise.reject(new Error('period'))),
    [from, to],
  );
  const files = useAction();
  const save = (table: Table) => files.run(() => download(`/reports/export${query({ table, from, to })}`, `${table}-${from}-to-${to}.csv`));
  /** The whole report, as it stands for this period, laid out for printing and sending. */
  const savePdf = () => files.run(() => download(`/reports/pdf${query({ from, to })}`, `fleet-report-${from}-to-${to}.pdf`));
  const csv = (table: Table, label = 'CSV') =>
    <button className="text-button" disabled={files.busy} onClick={() => void save(table)}><Download/> {label}</button>;
  const data = valid ? overview.data : undefined;
  const days = data ? data.days.length : 0;
  const span = days === 1 ? 'day' : `${days} days`;

  return <div className="content reveal module-page">
    <PageHeader eyebrow="REPORTS" title="Fleet report"
      summary={data
        ? <><b>{formatIsoDay(data.from, true)} – {formatIsoDay(data.to, true)}</b> · {count(days, 'day')} · days counted in {data.timezone === 'Africa/Harare' ? ZONE_LABEL : data.timezone}</>
        : 'Loading the report…'}
      actions={<>
        {csv('trips', 'All trips (CSV)')}
        <button className="primary secondary-button" disabled={files.busy || !valid} onClick={() => void savePdf()}><FileText/> Report (PDF)</button>
      </>} onRefresh={overview.reload} refreshing={overview.loading}/>

    <article className="panel work-panel">
      <div className="module-toolbar filter-bar">
        <Segments<Preset> label="Period" value={preset} onChange={setPreset} items={[
          { value: '7', label: '7 days' }, { value: '30', label: '30 days' }, { value: '90', label: '90 days' },
          { value: '365', label: '12 months' }, { value: 'custom', label: 'Custom' }]}/>
        {preset === 'custom' && <>
          <Field label="From"><input type="date" value={customFrom} max={today} onChange={event => setCustomFrom(event.target.value)}/></Field>
          <Field label="To"><input type="date" value={customTo} max={today} onChange={event => setCustomTo(event.target.value)}/></Field>
        </>}
      </div>
      <ErrorLine message={files.error}/>
    </article>

    {!valid ? <Notice kind="error" title="The period is the wrong way round">Choose a "from" date on or before the "to" date.</Notice>
      : <Loaded state={overview} loadingTitle="Adding up the period…">{report => <>
      <FigureBand label="Totals for the period">
        <Figure label="Distance" value={Math.round(report.totals.distanceM / 1_000).toLocaleString('en-GB')} unit="km"
          note={change(report.totals.distanceM, report.previous.distanceM, span)}/>
        <Figure label="Trips" value={report.totals.trips.toLocaleString('en-GB')} unit="trips"
          note={change(report.totals.trips, report.previous.trips, span)}/>
        <Figure label="Driving time" value={Math.round(driving(report.totals) / 3_600).toLocaleString('en-GB')} unit="hours"
          note={change(driving(report.totals), driving(report.previous), span)}/>
        <Figure label="Idling" tone="amber" value={report.totals.durationS ? Math.round((report.totals.idleS / report.totals.durationS) * 100) : 0} unit="% of engine time"
          note={`${formatHours(report.totals.idleS)} standing with the engine on`}/>
        <Figure label="Vehicles used" tone="green" value={report.totals.vehiclesActive} unit={`of ${report.vehiclesTotal}`}
          note={report.vehiclesTotal - report.totals.vehiclesActive > 0 ? `${count(report.vehiclesTotal - report.totals.vehiclesActive, 'vehicle')} did not move` : 'every vehicle moved'}/>
        <Figure label="Overspeeds" tone="coral" value={report.totals.overspeedCount.toLocaleString('en-GB')} unit="episodes"
          note={change(report.totals.overspeedCount, report.previous.overspeedCount, span)}/>
      </FigureBand>

      <InsightPanel key={`${from}:${to}`} from={from} to={to} editable={canEdit(user.role)}/>

      <WorkspacePanel eyebrow={report.days.length > 92 ? 'WEEK BY WEEK' : 'DAY BY DAY'} title={measureTitle(measure)}
        meta={report.days.length > 92 ? 'Each column is seven days' : 'Each column is one day'}
        action={<div className="chart-controls">
          <Segments<Measure> label="Measure" value={measure} onChange={setMeasure}
            items={[{ value: 'distance', label: 'Distance' }, { value: 'trips', label: 'Trips' }, { value: 'events', label: 'Driving events' }]}/>
          <button className="text-button" aria-pressed={asTable} onClick={() => setAsTable(current => !current)}>{asTable ? 'Show chart' : 'Show as table'}</button>
          {csv('days')}
        </div>}>
        <DailyChart days={report.days} measure={measure} asTable={asTable}/>
      </WorkspacePanel>

      <WorkspacePanel eyebrow="VEHICLES" title="By vehicle" meta="Most distance first; vehicles that did not move are listed too" action={csv('vehicles')}>
        <DataTable label="Report by vehicle" onSelect={id => onNavigate('detail', Number(id))}
          headers={['Vehicle', 'Days used', 'Trips', 'Distance', 'Driving', 'Idling', 'Top speed', 'Overspeeds', 'Harsh events']}
          empty={<Notice kind="empty" title="No vehicles"/>}
          rows={report.vehicles.map(vehicle => ({
            id: vehicle.vehicleId,
            risk: vehicle.trips === 0,
            cells: vehicle.trips === 0
              ? [<b>{vehicle.regNo}</b>, <StatusPill tone="warning">Did not move</StatusPill>, 0, '–', '–', '–', '–', vehicle.overspeedCount, harsh(vehicle)]
              : [<b>{vehicle.regNo}{vehicle.archived ? ' (archived)' : ''}</b>, `${vehicle.daysActive} of ${days}`, vehicle.trips.toLocaleString('en-GB'),
                formatKm(vehicle.distanceM), formatHours(driving(vehicle)), formatHours(vehicle.idleS), `${Math.round(vehicle.maxSpeedKmh)} km/h`,
                vehicle.overspeedCount, harsh(vehicle)],
          }))}/>
      </WorkspacePanel>

      <WorkspacePanel eyebrow="DRIVERS" title="By driver" meta="From driver tags; events per 100 km makes drivers with different distances comparable" action={csv('drivers')}>
        <DataTable label="Report by driver"
          headers={['Driver', 'Days driven', 'Trips', 'Distance', 'Driving', 'Top speed', 'Overspeeds', 'Harsh events', 'Events per 100 km']}
          empty={<Notice kind="empty" title="No driving in this period"/>}
          rows={report.drivers.map(driver => ({
            id: driver.driverId,
            cells: [driver.driverId === 0 ? <span className="muted">No driver identified</span> : <b>{driver.name}</b>,
              driver.daysActive, driver.trips.toLocaleString('en-GB'), formatKm(driver.distanceM), formatHours(driving(driver)),
              `${Math.round(driver.maxSpeedKmh)} km/h`, driver.overspeedCount, harsh(driver),
              driver.eventsPer100Km == null ? <span className="muted">Under 10 km</span> : driver.eventsPer100Km.toLocaleString('en-GB', { maximumFractionDigits: 1 })],
          }))}/>
      </WorkspacePanel>

      <section className="report-pair">
        <WorkspacePanel eyebrow="SITES" title="Visits to your sites" meta="Visits that began in the period" action={csv('sites')}>
          <DataTable label="Report by site" headers={['Site', 'Kind', 'Visits', 'Vehicles', 'Time at site']}
            onSelect={id => onNavigate('sites', Number(id))}
            empty={<Notice kind="empty" title="No visits in this period"
              action={<button className="secondary-button" onClick={() => onNavigate('sites')}>Open Sites</button>}>Sites are drawn under Sites; visits are counted from then on.</Notice>}
            rows={report.sites.map(site => ({
              id: site.geofenceId,
              cells: [<b>{site.name}</b>, SITE_LABEL[site.category], site.visits.toLocaleString('en-GB'), site.vehicles, formatHours(site.dwellS)],
            }))}/>
        </WorkspacePanel>
        <WorkspacePanel eyebrow="SPEED" title="Worst overspeeds" meta="Furthest over the limit first">
          <DataTable label="Worst overspeeds" headers={['Vehicle', 'Driver', 'When', 'Speed', 'Over by', 'Lasted', 'Where']}
            onSelect={id => { const hit = report.worstOverspeeds.find(row => row.eventId === id); if (hit) onNavigate('detail', hit.vehicleId); }}
            empty={<Notice kind="empty" title="No overspeeds in this period"/>}
            rows={report.worstOverspeeds.map(row => ({
              id: row.eventId,
              cells: [<b>{row.regNo}</b>, row.driverName ?? <span className="muted">Not identified</span>, formatDateTime(row.startTime),
                `${Math.round(row.maxSpeedKmh)} in a ${row.limitKmh} km/h limit`, `${Math.round(row.maxSpeedKmh - row.limitKmh)} km/h`,
                formatDuration(row.durationS), row.place ?? <span className="muted">Not at a site</span>],
            }))}/>
        </WorkspacePanel>
      </section>
      <p className="footnote">Trips count on the day they started. Report made {formatDateTime(report.generatedAt)}; it includes everything received up to that moment.</p>
    </>}</Loaded>}
  </div>;
}

/**
 * The optional AI-written summary. Shown only where Intrafleettech has switched it on for the client; asking is
 * for administrators and dispatchers, because each new answer is paid for.
 */
function InsightPanel({ from, to, editable }: { from: string; to: string; editable: boolean }) {
  const status = useLoad(() => api.get<InsightStatus>('/reports/insights/status'), []);
  const [question, setQuestion] = useState('');
  const [insight, setInsight] = useState<Insight | null>(null);
  const ask = useAction();
  useEffect(() => setInsight(null), [from, to]);
  if (!status.data?.available) return null;
  const run = () => ask.run(async () => {
    setInsight(await api.post<Insight>('/reports/insights', { from, to, question: question.trim() || null }));
  });
  return <WorkspacePanel eyebrow="AI SUMMARY" title="What stands out in this period"
    meta="Written by an AI model from the figures on this page. No positions and no driver names are sent.">
    <div className="panel-body">
      {editable ? <div className="insight-ask">
        <Field label="Question (optional)" hint="Leave empty for a summary of the period">
          <input value={question} maxLength={500} placeholder="For example: which vehicles idled the most?"
            onChange={event => setQuestion(event.target.value)}
            onKeyDown={event => { if (event.key === 'Enter' && !ask.busy) void run(); }}/>
        </Field>
        <button className="primary secondary-button" disabled={ask.busy} onClick={() => void run()}>
          <Sparkles/> {ask.busy ? 'Reading the figures…' : question.trim() ? 'Ask' : 'Summarise this period'}</button>
      </div> : <p className="footnote flush">An administrator or dispatcher can ask for a summary.</p>}
      <ErrorLine message={ask.error}/>
      {insight && <>
        <p className="insight-answer">{insight.answer}</p>
        <p className="footnote flush">AI-written {formatDateTime(insight.createdAt)}{insight.cached ? ' (stored answer for the same figures)' : ''}. It can be wrong: check a figure against the tables below before acting on it.</p>
      </>}
    </div>
  </WorkspacePanel>;
}
