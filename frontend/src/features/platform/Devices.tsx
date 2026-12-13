import { useMemo, useState } from 'react';
import { Plus, Search } from 'lucide-react';
import { api } from '../../api/client';
import type { ClientVehicle, Device, DeviceAssignment, Diagnostics, Tenant } from '../../api/types';
import type { Navigate } from '../../app/App';
import { useAction, useLoad, useNow } from '../../app/state';
import { DataTable, Dialog, ErrorLine, Field, KeyValues, Loaded, Notice, PageHeader, StatusPill, WorkspacePanel, type Tone } from '../../components/ModulePrimitives';
import { TrackerBenchReport, TrackerCommands } from './TrackerTools';
import { count, formatAgo, formatDateTime, formatDuration, formatPlace, formatSpeed } from '../../lib/format';

const STATUS_TONE: Record<Device['status'], Tone> = { STOCK: 'neutral', ACTIVE: 'healthy', RETIRED: 'critical' };
const STATUS_TEXT: Record<Device['status'], string> = { STOCK: 'In stock', ACTIVE: 'Active', RETIRED: 'Retired' };

/** Intrafleettech staff: tracker stock, assignment to client and vehicle, and what each tracker has been sending. */
export function Devices({ selectedId, onNavigate }: { selectedId?: number; onNavigate: Navigate }) {
  const now = useNow();
  const devices = useLoad(() => api.get<Device[]>('/platform/devices'), []);
  const tenants = useLoad(() => api.get<Tenant[]>('/platform/tenants'), []);
  const [search, setSearch] = useState('');
  const [adding, setAdding] = useState(false);
  const tenantName = (id: number) => tenants.data?.find(tenant => tenant.id === id)?.name ?? `Client ${id}`;
  const visible = useMemo(() => (devices.data ?? []).filter(device =>
    `${device.imei} ${device.model} ${device.simIccid ?? ''} ${device.simMsisdn ?? ''} ${tenantName(device.tenantId)}`.toLowerCase().includes(search.trim().toLowerCase())),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [devices.data, tenants.data, search]);
  const selected = devices.data?.find(device => device.id === selectedId);

  return <div className="content reveal module-page">
    <PageHeader eyebrow="PLATFORM" title="Trackers"
      summary={devices.data ? <><b>{count(devices.data.length, 'tracker')}</b> · {devices.data.filter(device => device.status === 'ACTIVE').length} active · {devices.data.filter(device => device.status === 'STOCK').length} in stock</> : 'Loading…'}
      actions={<button className="primary secondary-button" onClick={() => setAdding(true)}><Plus/> Add tracker</button>}
      onRefresh={devices.reload} refreshing={devices.loading}/>

    <WorkspacePanel eyebrow="STOCK AND FLEET" title="All trackers" meta="A tracker is created by IMEI, activated, then assigned to a client and a vehicle"
      action={<div className="module-search"><Search/><input aria-label="Search trackers" value={search} onChange={event => setSearch(event.target.value)} placeholder="Search IMEI, SIM or client"/></div>}>
      <Loaded state={devices}>{() => <DataTable label="Trackers" headers={['IMEI', 'Model', 'Status', 'Client', 'SIM', 'Last record']} selected={selectedId ?? null}
        onSelect={id => onNavigate('devices', Number(id))}
        empty={<Notice kind="empty" title={search ? 'No matching trackers' : 'No trackers yet'}>{search ? 'Change the search.' : 'Add the first tracker by its IMEI.'}</Notice>}
        rows={visible.map(device => ({
          id: device.id,
          cells: [<b className="mono">{device.imei}</b>, device.model,
            <StatusPill tone={STATUS_TONE[device.status]}>{STATUS_TEXT[device.status]}</StatusPill>,
            <span>{tenantName(device.tenantId)}<small>{device.vehicleId ? 'Fitted to a vehicle' : 'Not on a vehicle'}</small></span>,
            device.simMsisdn ?? device.simIccid ?? <span className="muted">Not recorded</span>,
            device.lastSeen ? formatAgo(device.lastSeen, now) : <span className="muted">Never</span>],
        }))}/>}</Loaded>
    </WorkspacePanel>

    {selected && <DeviceDetail key={selected.id} device={selected} tenants={tenants.data ?? []} tenantName={tenantName(selected.tenantId)} onChanged={devices.reload}/>}
    {adding && <DeviceForm onClose={() => setAdding(false)} onSaved={device => { setAdding(false); devices.reload(); onNavigate('devices', device.id); }}/>}
  </div>;
}

function DeviceForm({ onClose, onSaved }: { onClose: () => void; onSaved: (device: Device) => void }) {
  const [form, setForm] = useState({ imei: '', model: 'FMC150', simIccid: '', simMsisdn: '', configProfile: '' });
  const action = useAction();
  const set = (key: keyof typeof form) => (event: { target: { value: string } }) => setForm(current => ({ ...current, [key]: event.target.value }));
  const save = async () => {
    let saved: Device | undefined;
    if (await action.run(async () => {
      saved = await api.post<Device>('/platform/devices', { imei: form.imei, model: form.model, simIccid: form.simIccid || null, simMsisdn: form.simMsisdn || null, configProfile: form.configProfile || null });
    })) onSaved(saved!);
  };
  return <Dialog title="Add tracker" onClose={onClose}
    footer={<><button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !/^\d{15}$/.test(form.imei)} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save'}</button></>}>
    <div className="form-grid">
      <Field label="IMEI" hint="15 digits, from the label on the tracker"><input className="mono" inputMode="numeric" value={form.imei} maxLength={15} onChange={set('imei')} autoFocus/></Field>
      <Field label="Model"><select value={form.model} onChange={set('model')}><option>FMC150</option><option>FMC920</option></select></Field>
      <Field label="SIM ICCID" hint="Optional"><input className="mono" value={form.simIccid} maxLength={22} onChange={set('simIccid')}/></Field>
      <Field label="SIM phone number" hint="Optional"><input value={form.simMsisdn} maxLength={20} onChange={set('simMsisdn')}/></Field>
      <Field label="Configuration profile" hint="Optional: name of the saved profile"><input value={form.configProfile} maxLength={60} onChange={set('configProfile')}/></Field>
    </div>
    <ErrorLine message={action.error}/>
  </Dialog>;
}

function DeviceDetail({ device, tenants, tenantName, onChanged }: { device: Device; tenants: Tenant[]; tenantName: string; onChanged: () => void }) {
  const now = useNow();
  const base = `/platform/devices/${device.id}`;
  const diagnostics = useLoad(() => api.get<Diagnostics>(`${base}/diagnostics`), [device.id, device.lastSeen, device.status, device.vehicleId]);
  const [assigning, setAssigning] = useState(false);
  const [ignitionSource, setIgnitionSource] = useState(device.ignitionSource);
  const [offlineAfter, setOfflineAfter] = useState(device.offlineAfterS?.toString() ?? '');
  const [settingsSaved, setSettingsSaved] = useState(false);
  const action = useAction();
  const settings = useAction();
  const post = (step: string, question?: string) => async () => {
    if (question && !confirm(question)) return;
    if (await action.run(() => api.post(`${base}/${step}`))) onChanged();
  };
  const saveSettings = async () => {
    setSettingsSaved(false);
    if (await settings.run(() => api.put(`${base}/settings`, { ignitionSource, offlineAfterS: offlineAfter ? Number(offlineAfter) : null }))) {
      setSettingsSaved(true);
      onChanged();
    }
  };

  return <><section className="module-layout">
    <WorkspacePanel className="module-primary" eyebrow={`TRACKER ${device.imei}`} title="What it has been sending" meta="From the newest record and the last 24 hours"
      action={<button className="text-button" onClick={diagnostics.reload}>Refresh</button>}>
      <Loaded state={diagnostics}>{data => <>
        <KeyValues items={[
          ['Client', data.tenantName],
          ['Vehicle', data.regNo ?? 'Not on a vehicle'],
          ['Newest record', data.lastSeen ? `${formatDateTime(data.lastSeen)} (${formatAgo(data.lastSeen, now)})` : 'Nothing received yet'],
          ['Last heard by the server', data.lastReceivedAt ? formatAgo(data.lastReceivedAt, now) : 'Never'],
          ['State', data.offlineSince ? `Offline since ${formatDateTime(data.offlineSince)}` : data.liveStatus ?? 'No data'],
          ['Position', `${formatPlace(data.lat, data.lon)}${data.fixTime ? ` · fix ${formatAgo(data.fixTime, now)}` : ''}`],
          ['GPS', data.fixValid == null ? 'No reading' : `${data.fixValid ? 'Valid fix' : 'No valid fix'}${data.satellites != null ? ` · ${data.satellites} satellites` : ''}`],
          ['Speed / ignition', `${formatSpeed(data.speedKmh)} · ignition ${data.ignition == null ? 'not read' : data.ignition ? 'on' : 'off'}`],
          ['Mobile signal', data.gsmSignal == null ? 'No reading' : `${data.gsmSignal} of 5`],
          ['Supply voltage', data.supplyVoltageMv == null ? 'No reading' : `${(data.supplyVoltageMv / 1000).toFixed(1)} V`],
          ['Tracker battery', data.batteryVoltageMv == null ? 'No reading' : `${(data.batteryVoltageMv / 1000).toFixed(2)} V`],
          ['Records stored, last 24 h', data.positions24h.toLocaleString('en-GB')],
          ['Records refused', data.quarantined.toLocaleString('en-GB')],
        ]}/>
        <div className="panel-body">
          <h3 className="sub-title">Readings seen from this tracker</h3>
          {data.readingsSeen.length === 0 ? <p className="footnote">None yet.</p>
            : <div className="reading-chips">{data.readingsSeen.map(reading => <span key={reading.key} title={`Last seen ${formatDateTime(reading.lastSeen)}`}>
                <b>{reading.key}</b> {JSON.stringify(reading.sampleValue)}</span>)}</div>}
        </div>
      </>}</Loaded>
    </WorkspacePanel>

    <aside className="module-detail">
      <WorkspacePanel eyebrow="LIFE CYCLE" title={STATUS_TEXT[device.status]} meta={`${device.model} · with ${tenantName}`}>
        <div className="panel-body action-stack">
          <ErrorLine message={action.error}/>
          {device.status === 'STOCK' && <button className="primary secondary-button" disabled={action.busy} onClick={post('activate')}>Activate (register with the gateway)</button>}
          {device.status === 'ACTIVE' && <button className="primary secondary-button" disabled={action.busy} onClick={() => setAssigning(true)}>Assign to a client and vehicle</button>}
          {device.status !== 'RETIRED' && <button className="secondary-button danger-button" disabled={action.busy}
            onClick={post('retire', `Retire tracker ${device.imei}? Its records will no longer be accepted.`)}>Retire</button>}
          {device.status === 'RETIRED' && <button className="secondary-button" disabled={action.busy} onClick={post('reinstate')}>Reinstate</button>}
          {device.status === 'ACTIVE' && <button className="secondary-button" disabled={action.busy}
            onClick={post('reprocess', 'Derive all trips and events of this tracker again from its stored positions?')}>Derive trips and events again</button>}
        </div>
      </WorkspacePanel>
      <WorkspacePanel eyebrow="SETTINGS" title="How its records are read">
        <div className="panel-body">
          <div className="form-grid single">
            <Field label="Ignition comes from" hint="Movement: for trackers wired without an ignition line">
              <select value={ignitionSource} onChange={event => { setSettingsSaved(false); setIgnitionSource(event.target.value as Device['ignitionSource']); }}>
                <option value="AUTO">Automatic</option><option value="IGNITION">Ignition wire</option><option value="MOVEMENT">Movement sensor</option>
              </select>
            </Field>
            <Field label="Offline after silence of (s)" hint={`Empty uses the default (${formatDuration(7320)}).`}>
              <input type="number" min={60} max={2592000} value={offlineAfter} onChange={event => { setSettingsSaved(false); setOfflineAfter(event.target.value); }}/>
            </Field>
          </div>
          <ErrorLine message={settings.error}/>
          {settingsSaved && <p className="form-ok" role="status">Saved.</p>}
          <button className="secondary-button" disabled={settings.busy} onClick={() => void saveSettings()}>{settings.busy ? 'Saving…' : 'Save settings'}</button>
        </div>
      </WorkspacePanel>
    </aside>
    {assigning && <AssignForm device={device} tenants={tenants} onClose={() => setAssigning(false)} onSaved={() => { setAssigning(false); onChanged(); }}/>}
  </section>
  <AssignmentHistory device={device} tenants={tenants}/>
  <TrackerCommands device={device}/>
  <TrackerBenchReport device={device}/>
  </>;
}

/**
 * Where the tracker has been: every client and vehicle it was assigned to, newest first. Records are stamped with
 * the assignment in force at their own time, so this is also who owns which stretch of its history.
 */
function AssignmentHistory({ device, tenants }: { device: Device; tenants: Tenant[] }) {
  const history = useLoad(async () => {
    const assignments = await api.get<DeviceAssignment[]>(`/platform/devices/${device.id}/assignments`);
    // Registration numbers come from each client's vehicle list; one read per client that had it on a vehicle.
    const clients = [...new Set(assignments.filter(item => item.vehicleId != null).map(item => item.tenantId))];
    const lists = await Promise.all(clients.map(id => api.get<ClientVehicle[]>(`/platform/tenants/${id}/vehicles`).catch(() => [] as ClientVehicle[])));
    const regNo = new Map(lists.flat().map(vehicle => [vehicle.id, vehicle.regNo + (vehicle.archivedAt ? ' (archived)' : '')]));
    return { assignments: assignments.slice().reverse(), regNo };
  }, [device.id, device.tenantId, device.vehicleId, device.status]);
  const tenant = (id: number) => tenants.find(item => item.id === id);

  return <WorkspacePanel eyebrow="HISTORY" title="Where it has been" meta="Each record belongs to the client and vehicle that had the tracker at the record's own time">
    <Loaded state={history}>{data => <DataTable label="Assignment history of this tracker" headers={['From', 'Until', 'Client', 'Vehicle']}
      rows={data.assignments.map(item => ({
        id: item.id,
        cells: [
          <span className="nowrap">{item.validFrom ? formatDateTime(item.validFrom) : 'When it was added'}</span>,
          item.validTo ? <span className="nowrap">{formatDateTime(item.validTo)}</span> : <StatusPill tone={device.status === 'RETIRED' ? 'neutral' : 'healthy'}>Now</StatusPill>,
          tenant(item.tenantId)?.internal ? <span className="muted">In stock</span> : tenant(item.tenantId)?.name ?? `Client ${item.tenantId}`,
          item.vehicleId == null ? <span className="muted">Not on a vehicle</span> : <b>{data.regNo.get(item.vehicleId) ?? `Vehicle ${item.vehicleId}`}</b>,
        ],
      }))}/>}</Loaded>
  </WorkspacePanel>;
}

function AssignForm({ device, tenants, onClose, onSaved }: { device: Device; tenants: Tenant[]; onClose: () => void; onSaved: () => void }) {
  const [tenantId, setTenantId] = useState(String(device.tenantId));
  const [vehicleId, setVehicleId] = useState(device.vehicleId?.toString() ?? '');
  const vehicles = useLoad(() => api.get<ClientVehicle[]>(`/platform/tenants/${tenantId}/vehicles`), [tenantId]);
  const action = useAction();
  const free = vehicles.data?.filter(vehicle => !vehicle.archivedAt && (vehicle.deviceId == null || vehicle.deviceId === device.id)) ?? [];
  const save = () => action.run(() => api.post(`/platform/devices/${device.id}/assign`, { tenantId: Number(tenantId), vehicleId: vehicleId ? Number(vehicleId) : null }))
    .then(ok => { if (ok) onSaved(); });
  return <Dialog title={`Assign tracker ${device.imei}`} onClose={onClose}
    footer={<><button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy} onClick={() => void save()}>{action.busy ? 'Assigning…' : 'Assign from now'}</button></>}>
    <div className="form-grid">
      <Field label="Client"><select value={tenantId} onChange={event => { setTenantId(event.target.value); setVehicleId(''); }}>
        {tenants.map(tenant => <option key={tenant.id} value={tenant.id}>{tenant.name}{tenant.internal ? ' (stock)' : ''}</option>)}
      </select></Field>
      <Field label="Vehicle" hint="Only vehicles without a tracker are listed"><select value={vehicleId} onChange={event => setVehicleId(event.target.value)}>
        <option value="">Not on a vehicle</option>
        {free.map(vehicle => <option key={vehicle.id} value={vehicle.id}>{vehicle.regNo}</option>)}
      </select></Field>
    </div>
    <p className="footnote">Records received from now on belong to this client and vehicle. Earlier records stay with the previous owner.</p>
    <ErrorLine message={action.error}/>
  </Dialog>;
}
