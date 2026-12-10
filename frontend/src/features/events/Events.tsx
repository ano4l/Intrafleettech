import { useState } from 'react';
import { Check } from 'lucide-react';
import { api, query } from '../../api/client';
import type { EventType, FleetEvent } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLive, useLoad, useSession } from '../../app/state';
import { DataTable, ErrorLine, Field, Loaded, Notice, PageHeader, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { EVENT_LABEL, EVENT_TYPES, count, dayStartIso, eventEvidence, eventTone, formatDateTime, formatPlace, localDay } from '../../lib/format';

/** Everything the processing engine has flagged: overspeed, harsh driving, tag problems, unplugged and silent trackers. */
export function Events({ onNavigate }: { onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const today = localDay();
  const [from, setFrom] = useState(localDay(new Date(Date.now() - 6 * 86_400_000)));
  const [to, setTo] = useState(today);
  const [type, setType] = useState<EventType | ''>('');
  const [vehicleId, setVehicleId] = useState('');
  const [waiting, setWaiting] = useState(false);
  const valid = from <= to;
  const events = useLoad(
    () => valid
      ? api.get<FleetEvent[]>(`/events${query({ from: dayStartIso(from), to: new Date(Date.parse(dayStartIso(to)) + 86_400_000).toISOString(), type, vehicleId, unacknowledged: waiting, limit: 500 })}`)
      : Promise.resolve([]),
    [from, to, type, vehicleId, waiting],
  );
  const action = useAction();
  const acknowledge = async (event: FleetEvent) => {
    if (await action.run(() => api.post(`/events/${event.id}/acknowledge`))) { events.reload(); live.refreshSummary(); }
  };
  const reg = (id: number | null) => (id == null ? 'Unassigned tracker' : live.byId.get(id)?.regNo ?? `Vehicle ${id}`);
  const open = events.data?.filter(event => !event.acknowledgedAt).length;

  return <div className="content reveal module-page">
    <PageHeader eyebrow="EVENTS" title="Events"
      summary={events.data ? <><b>{count(events.data.length, 'event')}</b> in the period · {open} not acknowledged{events.data.length === 500 ? ' · showing the newest 500' : ''}</> : 'Loading events…'}
      onRefresh={events.reload} refreshing={events.loading}/>
    <ErrorLine message={action.error}/>

    <WorkspacePanel eyebrow="EVENT LOG" title="By time, newest first" meta="Acknowledging records who has seen an event; the first acknowledgement stands">
      <div className="module-toolbar filter-bar">
        <Field label="From"><input type="date" value={from} max={today} onChange={event => setFrom(event.target.value)}/></Field>
        <Field label="To"><input type="date" value={to} max={today} onChange={event => setTo(event.target.value)}/></Field>
        <Field label="Type"><select value={type} onChange={event => setType(event.target.value as EventType | '')}>
          <option value="">All types</option>
          {EVENT_TYPES.map(item => <option key={item} value={item}>{EVENT_LABEL[item]}</option>)}
        </select></Field>
        <Field label="Vehicle"><select value={vehicleId} onChange={event => setVehicleId(event.target.value)}>
          <option value="">All vehicles</option>
          {live.vehicles.map(vehicle => <option key={vehicle.id} value={vehicle.id}>{vehicle.regNo}</option>)}
        </select></Field>
        <label className="check-field"><input type="checkbox" checked={waiting} onChange={event => setWaiting(event.target.checked)}/><span>Only not acknowledged</span></label>
      </div>
      {!valid ? <Notice kind="error" title="The period is the wrong way round">Choose a "from" date on or before the "to" date.</Notice>
        : <Loaded state={events}>{list => <DataTable label="Events" headers={['Event', 'Vehicle', 'Driver', 'When', 'Detail', 'Where', 'Acknowledged']}
          empty={<Notice kind="empty" title="No events in this period">Widen the dates or clear the filters.</Notice>}
          rows={list.map(event => ({
            id: event.id,
            risk: !event.acknowledgedAt && eventTone(event.type) === 'critical',
            cells: [
              <StatusPill tone={eventTone(event.type)}>{EVENT_LABEL[event.type]}</StatusPill>,
              event.vehicleId == null ? <span className="muted">Unassigned tracker</span>
                : <button className="link-button" onClick={() => onNavigate('detail', event.vehicleId!)}>{reg(event.vehicleId)}</button>,
              event.driverName ?? (event.driverTag ? <span className="mono">Tag {event.driverTag}</span> : <span className="muted">Unknown</span>),
              formatDateTime(event.startTime),
              eventEvidence(event) || <span className="muted">No further detail</span>,
              <span className="mono">{formatPlace(event.lat, event.lon)}</span>,
              event.acknowledgedAt
                ? <span className="muted">{formatDateTime(event.acknowledgedAt)}</span>
                : canEdit(user.role)
                  ? <button className="secondary-button" disabled={action.busy} onClick={() => void acknowledge(event)}><Check/> Acknowledge</button>
                  : <StatusPill tone="warning">Waiting</StatusPill>,
            ],
          }))}/>}</Loaded>}
    </WorkspacePanel>
  </div>;
}
