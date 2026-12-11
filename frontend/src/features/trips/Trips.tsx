import { useState } from 'react';
import { api, query } from '../../api/client';
import type { Driver, Trip, TripDetail } from '../../api/types';
import type { Navigate } from '../../app/App';
import { useLive, useLoad } from '../../app/state';
import { MapView } from '../../components/MapView';
import { DataTable, Field, KeyValues, Loaded, Notice, PageHeader, WorkspacePanel } from '../../components/ModulePrimitives';
import { TripState } from '../dashboard/Dashboard';
import {
  EVENT_LABEL, count, dayStartIso, eventEvidence, eventTone, formatDateTime, formatDistance, formatDuration, formatPlace, localDay,
  secondsBetween,
} from '../../lib/format';

const DISTANCE_SOURCE = { CAN: 'engine mileage', ODOMETER: "the tracker's odometer", GPS: 'GPS positions' } as const;

/** Trip history: every trip of the client in a period, and the selected trip's path with what happened on it. */
export function Trips({ selectedId, onNavigate }: { selectedId?: number; onNavigate: Navigate }) {
  const live = useLive();
  const today = localDay();
  const [from, setFrom] = useState(localDay(new Date(Date.now() - 6 * 86_400_000)));
  const [to, setTo] = useState(today);
  const [vehicleId, setVehicleId] = useState('');
  const [driverId, setDriverId] = useState('');
  const drivers = useLoad(() => api.get<Driver[]>('/drivers'), []);
  const valid = from <= to;
  const trips = useLoad(
    () => valid
      ? api.get<Trip[]>(`/trips${query({ from: dayStartIso(from), to: new Date(Date.parse(dayStartIso(to)) + 86_400_000).toISOString(), vehicleId, driverId, limit: 500 })}`)
      : Promise.resolve([]),
    [from, to, vehicleId, driverId],
  );
  const detail = useLoad(() => (selectedId === undefined ? Promise.resolve(null) : api.get<TripDetail>(`/trips/${selectedId}`)), [selectedId]);
  const totals = trips.data ? { distance: trips.data.reduce((sum, trip) => sum + trip.distanceM, 0), count: trips.data.length } : null;

  return <div className="content reveal module-page">
    <PageHeader eyebrow="TRIP HISTORY" title="Trips"
      summary={totals ? <><b>{count(totals.count, 'trip')}</b> · {formatDistance(totals.distance)} in the period{totals.count === 500 ? ' · showing the newest 500' : ''}</> : 'Loading trips…'}
      onRefresh={trips.reload} refreshing={trips.loading}/>

    <section className="module-layout">
      <WorkspacePanel className="module-primary" eyebrow="TRIPS" title="By start time, newest first" meta="A trip runs from ignition on to ignition off">
        <div className="module-toolbar filter-bar">
          <Field label="From"><input type="date" value={from} max={today} onChange={event => setFrom(event.target.value)}/></Field>
          <Field label="To"><input type="date" value={to} max={today} onChange={event => setTo(event.target.value)}/></Field>
          <Field label="Vehicle"><select value={vehicleId} onChange={event => setVehicleId(event.target.value)}>
            <option value="">All vehicles</option>
            {live.vehicles.map(vehicle => <option key={vehicle.id} value={vehicle.id}>{vehicle.regNo}</option>)}
          </select></Field>
          <Field label="Driver"><select value={driverId} onChange={event => setDriverId(event.target.value)}>
            <option value="">All drivers</option>
            {drivers.data?.map(driver => <option key={driver.id} value={driver.id}>{driver.name}</option>)}
          </select></Field>
        </div>
        {!valid ? <Notice kind="error" title="The period is the wrong way round">Choose a "from" date on or before the "to" date.</Notice>
          : <Loaded state={trips}>{list => <DataTable label="Trips" selected={selectedId ?? null}
            headers={['Vehicle', 'Driver', 'Started', 'From → to', 'Duration', 'Distance', 'Top speed', 'State']}
            onSelect={id => onNavigate('trips', Number(id))}
            empty={<Notice kind="empty" title="No trips in this period">Widen the dates or clear the vehicle and driver filters.</Notice>}
            rows={list.map(trip => ({
              id: trip.id,
              cells: [
                <b>{trip.regNo}</b>,
                trip.driverName ?? (trip.driverTag ? <span className="mono">Tag {trip.driverTag}</span> : <span className="muted">No tag</span>),
                formatDateTime(trip.startTime),
                trip.startPlace || trip.endPlace
                  ? `${trip.startPlace ?? 'elsewhere'} → ${trip.endPlace ?? 'elsewhere'}` : <span className="muted">No site</span>,
                formatDuration(secondsBetween(trip.startTime, trip.endTime)),
                formatDistance(trip.distanceM),
                `${Math.round(trip.maxSpeedKmh)} km/h`,
                <TripState trip={trip}/>,
              ],
            }))}/>}</Loaded>}
      </WorkspacePanel>

      <aside className="module-detail">
        {selectedId === undefined
          ? <WorkspacePanel eyebrow="SELECTED TRIP" title="No trip selected"><Notice kind="empty" title="Choose a trip">Its path and events are drawn here.</Notice></WorkspacePanel>
          : <Loaded state={detail} loadingTitle="Loading the trip…">{data => data && <>
              <WorkspacePanel eyebrow="SELECTED TRIP" title={`${data.trip.regNo} · ${formatDateTime(data.trip.startTime)}`}
                meta={`${data.path.total.toLocaleString('en-GB')} GPS fixes${data.path.bucketSeconds ? ` · drawn as one per ${formatDuration(data.path.bucketSeconds)}` : ''}`}>
                <MapView label={`Path of the trip of ${data.trip.regNo}`} path={data.path.points} events={data.events} fitKey={data.trip.id}/>
                {data.path.points.length === 0 && <p className="footnote">No valid GPS fix was recorded during this trip.</p>}
                <KeyValues items={[
                  ['State', <TripState trip={data.trip}/>],
                  ['Driver', data.trip.driverName ?? (data.trip.driverTag ? `Tag ${data.trip.driverTag} (not assigned)` : 'No tag presented')],
                  ['Started', `${formatDateTime(data.trip.startTime)} · ${data.trip.startPlace ?? formatPlace(data.trip.startLat, data.trip.startLon)}`],
                  [data.trip.status === 'CLOSED' ? 'Ended' : 'Last record', `${formatDateTime(data.trip.endTime)} · ${data.trip.endPlace ?? formatPlace(data.trip.endLat, data.trip.endLon)}`],
                  ['Duration', formatDuration(secondsBetween(data.trip.startTime, data.trip.endTime))],
                  ['Distance', `${formatDistance(data.trip.distanceM)} (from ${DISTANCE_SOURCE[data.trip.distanceSource]})`],
                  ['Top speed', `${Math.round(data.trip.maxSpeedKmh)} km/h`],
                  ['Idle time', formatDuration(data.trip.idleS)],
                ]}/>
                <button className="text-button" onClick={() => onNavigate('detail', data.trip.vehicleId)}>Open {data.trip.regNo}</button>
              </WorkspacePanel>
              <WorkspacePanel eyebrow="ON THIS TRIP" title="Events" meta={`${data.events.length} recorded`}>
                {data.events.length === 0 ? <Notice kind="empty" title="No events on this trip"/>
                  : <div className="event-list">{data.events.map(event => <div key={event.id} className={`event-row tone-${eventTone(event.type)}`}>
                      <div className="event-main"><b>{EVENT_LABEL[event.type]}</b>
                        <small>{formatDateTime(event.startTime)} · {eventEvidence(event) || 'no further detail'}</small></div>
                    </div>)}</div>}
              </WorkspacePanel>
            </>}</Loaded>}
      </aside>
    </section>
  </div>;
}
