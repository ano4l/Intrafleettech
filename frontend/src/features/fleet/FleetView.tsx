import { useMemo, useState } from 'react';
import { Plus, Search } from 'lucide-react';
import { api } from '../../api/client';
import type { Vehicle, VehicleStatus } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLive, useNow, useSession } from '../../app/state';
import { MapView } from '../../components/MapView';
import { DataTable, Dialog, ErrorLine, Field, Notice, PageHeader, Segments, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { STATUS_LABEL, STATUS_TONE, formatAgo, formatPlace, formatSpeed } from '../../lib/format';

type Filter = 'ALL' | VehicleStatus;
const filters: { value: Filter; label: string }[] = [
  { value: 'ALL', label: 'All' }, { value: 'MOVING', label: 'Moving' }, { value: 'IDLING', label: 'Idling' },
  { value: 'PARKED', label: 'Parked' }, { value: 'OFFLINE', label: 'Offline' }, { value: 'NO_TRACKER', label: 'No tracker' },
];

export function FleetView({ query, onQueryChange, onNavigate }: { query: string; onQueryChange: (value: string) => void; onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const now = useNow();
  const [filter, setFilter] = useState<Filter>('ALL');
  const [adding, setAdding] = useState(false);
  const list = useMemo(() => {
    const needle = query.trim().toLowerCase();
    return live.vehicles.filter(vehicle => (filter === 'ALL' || vehicle.status === filter)
      && `${vehicle.regNo} ${vehicle.name ?? ''} ${vehicle.make ?? ''} ${vehicle.model ?? ''} ${vehicle.driverName ?? ''} ${vehicle.driverTag ?? ''}`.toLowerCase().includes(needle));
  }, [live.vehicles, query, filter]);

  return <div className="content reveal module-page">
    <PageHeader eyebrow="LIVE FLEET" title="Vehicles"
      summary={<><b>{list.length} of {live.vehicles.length} vehicles</b> · positions arrive over the live stream</>}
      actions={canEdit(user.role) && <button className="primary secondary-button" onClick={() => setAdding(true)}><Plus/> Add vehicle</button>}/>

    <WorkspacePanel eyebrow="MAP" title="Positions" meta={`${list.filter(vehicle => vehicle.lat != null).length} with a position`}>
      {live.vehicles.length === 0
        ? <Notice kind={live.stream === 'live' ? 'empty' : 'loading'} title={live.stream === 'live' ? 'No vehicles yet' : 'Connecting to the live stream…'}/>
        : <MapView label="Fleet positions" vehicles={list} onSelect={id => onNavigate('detail', id)} fitKey={`${filter}|${query}`}/>}
    </WorkspacePanel>

    <WorkspacePanel eyebrow="DIRECTORY" title="Vehicle list" meta="Sorted by registration"
      action={<div className="module-search"><Search/><input aria-label="Search vehicles" value={query} onChange={event => onQueryChange(event.target.value)} placeholder="Search registration, vehicle or driver"/></div>}>
      <div className="module-toolbar"><Segments<Filter> label="Filter vehicles by status" items={filters} value={filter} onChange={setFilter}/></div>
      <DataTable label="Vehicles" headers={['Vehicle', 'Status', 'Speed', 'Driver', 'Last record', 'Position', 'Tracker']}
        onSelect={id => onNavigate('detail', Number(id))}
        empty={<Notice kind="empty" title="No matching vehicles" action={<button className="secondary-button" onClick={() => { setFilter('ALL'); onQueryChange(''); }}>Clear filters</button>}>
          Change the search or the status filter.</Notice>}
        rows={list.map(vehicle => ({
          id: vehicle.id,
          risk: vehicle.status === 'OFFLINE',
          cells: [
            <span><b>{vehicle.regNo}</b><small>{[vehicle.make, vehicle.model, vehicle.name].filter(Boolean).join(' · ') || 'No details'}</small></span>,
            <span><StatusPill tone={STATUS_TONE[vehicle.status]}>{STATUS_LABEL[vehicle.status]}</StatusPill>
              {vehicle.statusSince && <small>since {formatAgo(vehicle.statusSince, now).replace(' ago', '')}</small>}</span>,
            vehicle.status === 'MOVING' || vehicle.status === 'IDLING' ? formatSpeed(vehicle.speedKmh) : <span className="muted">Not moving</span>,
            vehicle.driverName ?? (vehicle.driverTag ? <span className="mono">Tag {vehicle.driverTag}</span> : <span className="muted">No tag presented</span>),
            vehicle.deviceTime ? formatAgo(vehicle.deviceTime, now) : <span className="muted">Never</span>,
            <span className="mono">{formatPlace(vehicle.lat, vehicle.lon)}</span>,
            vehicle.deviceModel ?? <span className="muted">None fitted</span>,
          ],
        }))}/>
    </WorkspacePanel>

    {adding && <VehicleForm onClose={() => setAdding(false)} onSaved={vehicle => { setAdding(false); onNavigate('detail', vehicle.id); }}/>}
  </div>;
}

/** Add a vehicle, or change one (speed limit and details). The live stream picks the change up within seconds. */
export function VehicleForm({ vehicle, onClose, onSaved, onArchived }: {
  vehicle?: Vehicle; onClose: () => void; onSaved: (vehicle: Vehicle) => void;
  /** Given when the vehicle may be archived from this dialog. */
  onArchived?: () => void;
}) {
  const [form, setForm] = useState({
    regNo: vehicle?.regNo ?? '', name: vehicle?.name ?? '', make: vehicle?.make ?? '', model: vehicle?.model ?? '',
    year: vehicle?.year?.toString() ?? '', speedLimitKmh: vehicle?.speedLimitKmh?.toString() ?? '',
    requiresDriverTag: vehicle?.requiresDriverTag ?? false,
  });
  const action = useAction();
  const set = (key: keyof typeof form) => (event: { target: { value: string } }) => setForm(current => ({ ...current, [key]: event.target.value }));
  const save = async () => {
    const body = {
      regNo: form.regNo, name: form.name || null, make: form.make || null, model: form.model || null,
      year: form.year ? Number(form.year) : null, speedLimitKmh: form.speedLimitKmh ? Number(form.speedLimitKmh) : null,
      requiresDriverTag: form.requiresDriverTag,
    };
    let saved: Vehicle | undefined;
    if (await action.run(async () => { saved = vehicle ? await api.put<Vehicle>(`/vehicles/${vehicle.id}`, body) : await api.post<Vehicle>('/vehicles', body); })) {
      onSaved(saved!);
    }
  };
  const archive = async () => {
    if (!vehicle || !confirm(`Archive ${vehicle.regNo}? It leaves the fleet and cannot be brought back; its trips, events and reports are kept. `
      + 'The registration can be used again for a new vehicle.')) return;
    if (await action.run(() => api.del(`/vehicles/${vehicle.id}`))) onArchived?.();
  };
  return <Dialog title={vehicle ? `Edit ${vehicle.regNo}` : 'Add vehicle'} onClose={onClose}
    footer={<>{vehicle && onArchived && <button className="secondary-button danger-button" disabled={action.busy} onClick={() => void archive()}>Archive vehicle</button>}
      <button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !form.regNo.trim()} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save'}</button></>}>
    <div className="form-grid">
      <Field label="Registration number"><input value={form.regNo} maxLength={20} onChange={set('regNo')} autoFocus/></Field>
      <Field label="Name" hint="Optional: fleet number or nickname"><input value={form.name} maxLength={100} onChange={set('name')}/></Field>
      <Field label="Make"><input value={form.make} maxLength={60} onChange={set('make')}/></Field>
      <Field label="Model"><input value={form.model} maxLength={60} onChange={set('model')}/></Field>
      <Field label="Year"><input type="number" min={1950} max={2100} value={form.year} onChange={set('year')}/></Field>
      <Field label="Speed limit (km/h)" hint="Empty uses your organisation's default"><input type="number" min={10} max={200} value={form.speedLimitKmh} onChange={set('speedLimitKmh')}/></Field>
    </div>
    <label className="check-field">
      <input type="checkbox" checked={form.requiresDriverTag} onChange={event => setForm(current => ({ ...current, requiresDriverTag: event.target.checked }))}/>
      <span>Report trips driven without a driver tag</span>
    </label>
    <ErrorLine message={action.error}/>
  </Dialog>;
}
