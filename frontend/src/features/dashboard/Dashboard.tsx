import { useState } from 'react';
import { ArrowUpRight, Check } from 'lucide-react';
import { api, query } from '../../api/client';
import type { FleetEvent, Trip, VehicleStatus } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLive, useLoad, useNow, useSession } from '../../app/state';
import { Figure, FigureBand } from '../../components/ControlCenter';
import { MapView } from '../../components/MapView';
import { DataTable, ErrorLine, Loaded, Notice, PageHeader, Segments, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import {
  EVENT_LABEL, STATUS_LABEL, ZONE_LABEL, count, eventEvidence, eventTone, formatAgo, formatDateTime, formatDistance, formatDuration,
  secondsBetween,
} from '../../lib/format';

type MapFilter = 'ALL' | VehicleStatus;

export function Dashboard({ onNavigate }: { onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const now = useNow();
  const [filter, setFilter] = useState<MapFilter>('ALL');
  const events = useLoad(() => api.get<FleetEvent[]>(`/events${query({ unacknowledged: true, limit: 8 })}`), [live.summary?.unacknowledgedEvents]);
  const trips = useLoad(() => api.get<Trip[]>(`/trips${query({ limit: 8 })}`), [live.summary?.tripsToday]);
  const acknowledge = useAction();
  const summary = live.summary;
  const shown = filter === 'ALL' ? live.vehicles : live.vehicles.filter(vehicle => vehicle.status === filter);
  const reg = (vehicleId: number | null) => (vehicleId == null ? 'Unassigned tracker' : live.byId.get(vehicleId)?.regNo ?? `Vehicle ${vehicleId}`);

  return <div className="content reveal control-dashboard">
    <PageHeader eyebrow="OVERVIEW" title={user.tenantName ?? 'Fleet'}
      summary={summary
        ? <><b>{count(summary.vehicles, 'vehicle')}</b> · {summary.withTracker} with a tracker · figures for {summary.day} ({ZONE_LABEL})</>
        : 'Loading the fleet…'}/>

    <FigureBand label="Fleet right now and today">
      <Figure label="Moving" value={summary?.moving ?? '…'} unit="vehicles" note="ignition on, in motion" onClick={() => setFilter('MOVING')}/>
      <Figure label="Idling" value={summary?.idling ?? '…'} unit="vehicles" note="ignition on, standing" tone="amber" onClick={() => setFilter('IDLING')}/>
      <Figure label="Parked" value={summary?.parked ?? '…'} unit="vehicles" note="ignition off" tone="green" onClick={() => setFilter('PARKED')}/>
      <Figure label="Offline" value={summary?.offline ?? '…'} unit="trackers" note="silent past their limit" tone={summary?.offline ? 'coral' : 'green'} onClick={() => setFilter('OFFLINE')}/>
      <Figure label="Trips today" value={summary?.tripsToday ?? '…'} unit="started" note={summary ? `${formatDistance(summary.distanceTodayM)} driven` : ''} onClick={() => onNavigate('trips')}/>
      <Figure label="Overspeed today" value={summary?.overspeedToday ?? '…'} unit="events" note={summary ? `${summary.unacknowledgedEvents} to acknowledge (last 7 days)` : ''}
        tone={summary?.overspeedToday ? 'coral' : 'green'} onClick={() => onNavigate('events')}/>
    </FigureBand>

    <div className="dashboard-grid control-grid">
      <WorkspacePanel className="fleet-map" eyebrow="LIVE MAP" title="Where the fleet is"
        meta={`${shown.filter(vehicle => vehicle.lat != null).length} of ${shown.length} shown have a position · updated ${live.updatedAt ? formatAgo(new Date(live.updatedAt).toISOString(), now) : 'never'}`}
        action={<Segments<MapFilter> label="Filter the map by status" value={filter} onChange={setFilter}
          items={[{ value: 'ALL', label: 'All' }, { value: 'MOVING', label: 'Moving' }, { value: 'IDLING', label: 'Idling' }, { value: 'PARKED', label: 'Parked' }, { value: 'OFFLINE', label: 'Offline' }]}/>}>
        {live.vehicles.length === 0 && live.stream !== 'live'
          ? <Notice kind="loading" title="Connecting to the live stream…"/>
          : live.vehicles.length === 0
            ? <Notice kind="empty" title="No vehicles yet">Vehicles appear here once they are registered and a tracker is fitted.</Notice>
            : <MapView label="Live fleet map" vehicles={shown} onSelect={id => onNavigate('detail', id)} fitKey={filter}/>}
      </WorkspacePanel>

      <aside className="operations-rail">
        <WorkspacePanel eyebrow="NEEDS ATTENTION" title="Events to acknowledge" meta="Newest first"
          action={<button className="text-button" onClick={() => onNavigate('events')}>All events <ArrowUpRight/></button>}>
          <ErrorLine message={acknowledge.error}/>
          <Loaded state={events}>{list => list.length === 0
            ? <Notice kind="empty" title="Nothing waiting">Every event has been acknowledged.</Notice>
            : <div className="event-list">{list.map(event => <div key={event.id} className={`event-row tone-${eventTone(event.type)}`}>
                <button className="event-main" onClick={() => event.vehicleId != null && onNavigate('detail', event.vehicleId)}>
                  <b>{reg(event.vehicleId)} · {EVENT_LABEL[event.type]}</b>
                  <small>{formatDateTime(event.startTime)} · {eventEvidence(event) || 'no further detail'}{event.driverName ? ` · ${event.driverName}` : ''}</small>
                </button>
                {canEdit(user.role) && <button className="secondary-button" disabled={acknowledge.busy}
                  onClick={async () => { if (await acknowledge.run(() => api.post(`/events/${event.id}/acknowledge`))) { events.reload(); live.refreshSummary(); } }}>
                  <Check/> Acknowledge
                </button>}
              </div>)}</div>}</Loaded>
        </WorkspacePanel>
      </aside>
    </div>

    <WorkspacePanel eyebrow="LATEST" title="Recent trips" meta="The last eight trips across the fleet, newest first"
      action={<button className="text-button" onClick={() => onNavigate('trips')}>Trip history <ArrowUpRight/></button>}>
      <Loaded state={trips}>{list => <DataTable label="Recent trips" headers={['Vehicle', 'Driver', 'Started', 'Duration', 'Distance', 'Top speed', 'State']}
        onSelect={id => onNavigate('trips', Number(id))}
        empty={<Notice kind="empty" title="No trips in the last seven days"/>}
        rows={list.map(trip => ({
          id: trip.id,
          cells: [
            <b>{trip.regNo}</b>,
            trip.driverName ?? (trip.driverTag ? <span className="mono">Tag {trip.driverTag}</span> : <span className="muted">No tag</span>),
            formatDateTime(trip.startTime),
            formatDuration(secondsBetween(trip.startTime, trip.endTime)),
            formatDistance(trip.distanceM),
            `${Math.round(trip.maxSpeedKmh)} km/h`,
            <TripState trip={trip}/>,
          ],
        }))}/>}</Loaded>
    </WorkspacePanel>

    {summary && summary.noData + summary.noGps > 0 && <p className="footnote">
      {summary.noData > 0 && <>{summary.noData} fitted {summary.noData === 1 ? 'tracker has' : 'trackers have'} not reported yet. </>}
      {summary.noGps > 0 && <>{summary.noGps} {summary.noGps === 1 ? 'vehicle is' : 'vehicles are'} reporting without a GPS fix ({STATUS_LABEL.NO_GPS}).</>}
    </p>}
  </div>;
}

export function TripState({ trip }: { trip: Trip }) {
  if (trip.status === 'CLOSED') return <span className="nowrap">Ended {formatDateTime(trip.endTime)}</span>;
  // An open trip whose tracker went silent has not been seen to end: say when it was last seen, not "in progress".
  if (trip.trackerOffline) return <StatusPill tone="critical">Tracker offline · last seen {formatDateTime(trip.endTime)}</StatusPill>;
  return <StatusPill tone="blue">In progress</StatusPill>;
}
