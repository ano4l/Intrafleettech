import { useMemo, useState } from 'react';
import { ArrowLeft, Pencil } from 'lucide-react';
import { api, query } from '../../api/client';
import type { FleetEvent, Path, Reading, Telemetry, Trip, Vehicle } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useLive, useLoad, useNow, useSession } from '../../app/state';
import { MapView } from '../../components/MapView';
import { DataTable, KeyValues, Loaded, Notice, PageHeader, Segments, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { TripState } from '../dashboard/Dashboard';
import { VehicleForm } from '../fleet/FleetView';
import {
  EVENT_LABEL, STATUS_LABEL, STATUS_TONE, eventEvidence, eventTone, formatAgo, formatDateTime, formatDistance, formatDuration,
  formatPlace, formatSpeed, secondsBetween,
} from '../../lib/format';

const READING_LABEL: Record<string, string> = {
  mileage: 'Mileage', engineTime: 'Engine time', fuelLevel: 'Fuel level', fuelLevelPercent: 'Fuel level', fuelUsed: 'Fuel used',
  fuelRate: 'Fuel rate', engineSpeed: 'Engine speed', vehicleSpeed: 'Vehicle speed (engine)', acceleratorPedal: 'Accelerator pedal',
  coolantTemperature: 'Coolant temperature', supplyVoltage: 'Supply voltage',
};

/** Readings arrive in base units (m, min, mV); show them in the units people use. */
function readingValue(reading: Reading): string {
  if (typeof reading.value !== 'number') return String(reading.value ?? '');
  let value = reading.value;
  let unit = reading.unit;
  if (unit === 'm' && Math.abs(value) >= 1000) { value /= 1000; unit = 'km'; }
  else if (unit === 'min' && Math.abs(value) >= 120) { value /= 60; unit = 'h'; }
  else if (unit === 'mV') { value /= 1000; unit = 'V'; }
  const text = Math.abs(value) >= 1000 ? Math.round(value).toLocaleString('en-GB') : Number.isInteger(value) ? String(value) : value.toFixed(1);
  return `${text} ${unit}`.trim();
}

type Period = '24h' | '7d';

export function VehicleDetail({ vehicleId, onNavigate }: { vehicleId: number; onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const now = useNow();
  const [period, setPeriod] = useState<Period>('24h');
  const [editing, setEditing] = useState(false);
  const vehicle = live.byId.get(vehicleId);
  const record = useLoad(() => api.get<Vehicle>(`/vehicles/${vehicleId}`), [vehicleId]);
  // Read again when a new record arrives, at most as often as the stream delivers one.
  const telemetry = useLoad(() => api.get<Telemetry>(`/vehicles/${vehicleId}/telemetry`), [vehicleId, vehicle?.deviceTime]);
  const range = useMemo(() => {
    const to = new Date();
    return { from: new Date(to.getTime() - (period === '24h' ? 24 : 168) * 3_600_000).toISOString(), to: to.toISOString() };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [period, vehicle?.statusSince]);
  const path = useLoad(() => api.get<Path>(`/vehicles/${vehicleId}/positions${query({ ...range, maxPoints: 1500 })}`), [vehicleId, range]);
  const trips = useLoad(() => api.get<Trip[]>(`/trips${query({ vehicleId, limit: 20 })}`), [vehicleId, vehicle?.statusSince]);
  const events = useLoad(() => api.get<FleetEvent[]>(`/events${query({ vehicleId, limit: 20 })}`), [vehicleId, vehicle?.statusSince]);

  if (!vehicle) {
    return <div className="content reveal module-page">
      {live.stream === 'live' && live.updatedAt
        ? <Notice kind="empty" title="Vehicle not found" action={<button className="secondary-button" onClick={() => onNavigate('vehicles')}>Back to the fleet</button>}>
            It may have been archived, or it belongs to another organisation.</Notice>
        : <Notice kind="loading" title="Loading the vehicle…"/>}
    </div>;
  }

  const available = telemetry.data?.readings.filter(reading => reading.available) ?? [];
  const moving = vehicle.status === 'MOVING' || vehicle.status === 'IDLING';

  return <div className="content reveal module-page">
    <PageHeader eyebrow="VEHICLE"
      title={<><button className="back icon-button" onClick={() => onNavigate('vehicles')} aria-label="Back to the fleet"><ArrowLeft/></button> {vehicle.regNo} <StatusPill tone={STATUS_TONE[vehicle.status]}>{STATUS_LABEL[vehicle.status]}</StatusPill></>}
      summary={<>{[vehicle.make, vehicle.model, vehicle.year, vehicle.name].filter(Boolean).join(' · ') || 'No details recorded'}
        {vehicle.statusSince && <> · {STATUS_LABEL[vehicle.status].toLowerCase()} since {formatDateTime(vehicle.statusSince)}</>}</>}
      actions={canEdit(user.role) && record.data && <button className="secondary-button" onClick={() => setEditing(true)}><Pencil/> Edit</button>}/>

    <section className="telemetry-band" aria-label="Latest record">
      <Cell label="SPEED" value={moving ? formatSpeed(vehicle.speedKmh) : '0 km/h'} context={`Limit ${record.data?.speedLimitKmh ?? vehicle.speedLimitKmh ?? 'organisation default'}${record.data?.speedLimitKmh ?? vehicle.speedLimitKmh ? ' km/h' : ''}`}/>
      <Cell label="IGNITION" value={vehicle.ignition == null ? 'No reading' : vehicle.ignition ? 'On' : 'Off'} context={vehicle.deviceModel ? `Tracker ${vehicle.deviceModel}` : 'No tracker fitted'}/>
      <Cell label="DRIVER" value={vehicle.driverName ?? (vehicle.driverTag ? `Tag ${vehicle.driverTag}` : 'No tag presented')} context={vehicle.driverName && vehicle.driverTag ? `Tag ${vehicle.driverTag}` : vehicle.driverTag ? 'Tag not assigned to a driver' : 'From the driver tag reader'}/>
      <Cell label="LAST RECORD" value={vehicle.deviceTime ? formatAgo(vehicle.deviceTime, now) : 'Never'} context={vehicle.deviceTime ? formatDateTime(vehicle.deviceTime) : 'Nothing received yet'} tone={vehicle.status === 'OFFLINE' ? 'critical' : 'normal'}/>
      <Cell label="POSITION" value={formatPlace(vehicle.lat, vehicle.lon)} context={vehicle.fixTime ? `GPS fix ${formatAgo(vehicle.fixTime, now)}` : 'No valid GPS fix yet'} tone={vehicle.status === 'NO_GPS' ? 'warning' : 'normal'}/>
    </section>

    <section className="module-layout">
      <WorkspacePanel className="module-primary" eyebrow="WHERE IT HAS BEEN" title={period === '24h' ? 'Last 24 hours' : 'Last 7 days'}
        meta={path.data ? `${path.data.total.toLocaleString('en-GB')} GPS fixes${path.data.bucketSeconds ? ` · drawn as one per ${formatDuration(path.data.bucketSeconds)}` : ''}` : 'Loading the path…'}
        action={<Segments<Period> label="Period" value={period} onChange={setPeriod} items={[{ value: '24h', label: '24 hours' }, { value: '7d', label: '7 days' }]}/>}>
        <MapView label={`Path and position of ${vehicle.regNo}`} vehicles={[vehicle]} path={path.data?.points} tall fitKey={`${vehicleId}|${period}|${path.data ? 'path' : 'none'}`}/>
        {path.error && <p className="footnote">The path could not be loaded: {path.error}</p>}
      </WorkspacePanel>

      <aside className="module-detail">
        <WorkspacePanel eyebrow="ENGINE DATA" title="Readings this vehicle delivers"
          meta={telemetry.data?.recordTime ? `Newest record ${formatDateTime(telemetry.data.recordTime)}` : undefined}>
          <Loaded state={telemetry}>{() => available.length === 0
            ? <Notice kind="empty" title="No engine readings">{vehicle.deviceModel === 'FMC150'
                ? 'The tracker has not delivered engine (CAN) readings from this vehicle.'
                : vehicle.deviceModel ? 'This tracker model reads position, ignition and supply voltage only.' : 'No tracker is fitted.'}</Notice>
            : <KeyValues items={available.map(reading => [READING_LABEL[reading.name] ?? reading.name,
                <span title={reading.seenAt ? `Last seen ${formatDateTime(reading.seenAt)}` : undefined}>{readingValue(reading)}</span>])}/>}</Loaded>
        </WorkspacePanel>

        <WorkspacePanel eyebrow="EVENTS" title="Latest events" meta="Last seven days">
          <Loaded state={events}>{list => list.length === 0 ? <Notice kind="empty" title="No events"/>
            : <div className="event-list">{list.slice(0, 8).map(event => <div key={event.id} className={`event-row tone-${eventTone(event.type)}`}>
                <div className="event-main"><b>{EVENT_LABEL[event.type]}</b>
                  <small>{formatDateTime(event.startTime)} · {eventEvidence(event) || 'no further detail'}{event.acknowledgedAt ? ' · acknowledged' : ''}</small></div>
              </div>)}</div>}</Loaded>
        </WorkspacePanel>
      </aside>
    </section>

    <WorkspacePanel eyebrow="TRIPS" title="Trips of this vehicle" meta="Last seven days, newest first">
      <Loaded state={trips}>{list => <DataTable label="Trips of this vehicle" headers={['Started', 'Driver', 'Duration', 'Distance', 'Top speed', 'Idle', 'State']}
        onSelect={id => onNavigate('trips', Number(id))}
        empty={<Notice kind="empty" title="No trips in the last seven days"/>}
        rows={list.map(trip => ({
          id: trip.id,
          cells: [
            formatDateTime(trip.startTime),
            trip.driverName ?? (trip.driverTag ? <span className="mono">Tag {trip.driverTag}</span> : <span className="muted">No tag</span>),
            formatDuration(secondsBetween(trip.startTime, trip.endTime)),
            formatDistance(trip.distanceM),
            `${Math.round(trip.maxSpeedKmh)} km/h`,
            formatDuration(trip.idleS),
            <TripState trip={trip}/>,
          ],
        }))}/>}</Loaded>
    </WorkspacePanel>

    {editing && record.data && <VehicleForm vehicle={record.data} onClose={() => setEditing(false)} onSaved={() => { setEditing(false); record.reload(); }}
      onArchived={() => { setEditing(false); onNavigate('vehicles'); }}/>}
  </div>;
}

function Cell({ label, value, context, tone = 'normal' }: { label: string; value: string; context: string; tone?: 'normal' | 'warning' | 'critical' }) {
  return <div className={`telemetry-cell ${tone}`}><span>{label}</span><b>{value}</b><small>{context}</small></div>;
}
