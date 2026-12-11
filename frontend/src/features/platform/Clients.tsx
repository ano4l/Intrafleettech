import { useEffect, useState } from 'react';
import { Plus } from 'lucide-react';
import { api } from '../../api/client';
import type { ClientUser, ClientVehicle, Tenant, TenantSettings, TenantReporting } from '../../api/types';
import type { Navigate } from '../../app/App';
import { useAction, useLoad } from '../../app/state';
import { DataTable, Dialog, ErrorLine, Field, Loaded, Notice, PageHeader, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { ROLE_SHORT, UserForm } from '../users/Users';
import { count, formatDateTime } from '../../lib/format';

/** Intrafleettech staff: the clients, and for each one its users, vehicles and processing rules. */
export function Clients({ selectedId, onNavigate }: { selectedId?: number; onNavigate: Navigate }) {
  const tenants = useLoad(() => api.get<Tenant[]>('/platform/tenants'), []);
  const [adding, setAdding] = useState(false);
  const selected = tenants.data?.find(tenant => tenant.id === selectedId);
  return <div className="content reveal module-page">
    <PageHeader eyebrow="PLATFORM" title="Clients"
      summary={tenants.data ? <><b>{count(tenants.data.filter(tenant => !tenant.internal).length, 'client')}</b> · each client sees only its own vehicles, drivers and trips</> : 'Loading…'}
      actions={<button className="primary secondary-button" onClick={() => setAdding(true)}><Plus/> Add client</button>}/>

    <WorkspacePanel eyebrow="CLIENTS" title="Organisations" meta="The stock entry holds trackers that are not with a client">
      <Loaded state={tenants}>{list => <DataTable label="Clients" headers={['Client', 'Status', 'Created']} selected={selectedId ?? null}
        onSelect={id => onNavigate('clients', Number(id))}
        rows={list.map(tenant => ({
          id: tenant.id,
          cells: [<b>{tenant.name}</b>,
            tenant.internal ? <StatusPill tone="neutral">Internal stock</StatusPill>
              : <StatusPill tone={tenant.status === 'ACTIVE' ? 'healthy' : 'critical'}>{tenant.status === 'ACTIVE' ? 'Active' : 'Suspended'}</StatusPill>,
            formatDateTime(tenant.createdAt)],
        }))}/>}</Loaded>
    </WorkspacePanel>

    {selected && !selected.internal && <ClientDetail key={selected.id} tenant={selected} onChanged={tenants.reload}/>}
    {selected?.internal && <p className="footnote">The internal stock entry has no users, vehicles or rules. Trackers in stock are listed under Trackers.</p>}

    {adding && <ClientForm onClose={() => setAdding(false)} onSaved={tenant => { setAdding(false); tenants.reload(); onNavigate('clients', tenant.id); }}/>}
  </div>;
}

function ClientForm({ onClose, onSaved }: { onClose: () => void; onSaved: (tenant: Tenant) => void }) {
  const [name, setName] = useState('');
  const action = useAction();
  return <Dialog title="Add client" onClose={onClose}
    footer={<><button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !name.trim()}
        onClick={async () => { let saved: Tenant | undefined; if (await action.run(async () => { saved = await api.post<Tenant>('/platform/tenants', { name }); })) onSaved(saved!); }}>
        {action.busy ? 'Saving…' : 'Save'}</button></>}>
    <Field label="Client name"><input value={name} maxLength={120} onChange={event => setName(event.target.value)} autoFocus/></Field>
    <ErrorLine message={action.error}/>
  </Dialog>;
}

function ClientDetail({ tenant, onChanged }: { tenant: Tenant; onChanged: () => void }) {
  const base = `/platform/tenants/${tenant.id}`;
  const users = useLoad(() => api.get<ClientUser[]>(`${base}/users`), [tenant.id]);
  const vehicles = useLoad(() => api.get<ClientVehicle[]>(`${base}/vehicles`), [tenant.id]);
  const [addingUser, setAddingUser] = useState(false);
  const [addingVehicle, setAddingVehicle] = useState(false);
  const status = useAction();
  const suspended = tenant.status === 'SUSPENDED';
  const toggle = async () => {
    if (!suspended && !confirm(`Suspend ${tenant.name}? Its users will not be able to sign in. Tracking continues.`)) return;
    if (await status.run(() => api.put(base, { name: tenant.name, status: suspended ? 'ACTIVE' : 'SUSPENDED' }))) onChanged();
  };
  return <>
    <section className="module-layout">
      <WorkspacePanel className="module-primary" eyebrow={tenant.name.toUpperCase()} title="Vehicles" meta="A tracker is fitted to a vehicle under Trackers"
        action={<button className="text-button" onClick={() => setAddingVehicle(true)}><Plus/> Add vehicle</button>}>
        <Loaded state={vehicles}>{list => <DataTable label={`Vehicles of ${tenant.name}`} headers={['Registration', 'Vehicle', 'Speed limit', 'Tracker']}
          empty={<Notice kind="empty" title="No vehicles yet">Add a vehicle, then assign a tracker to it under Trackers.</Notice>}
          rows={list.map(vehicle => ({
            id: vehicle.id,
            cells: [<b>{vehicle.regNo}{vehicle.archivedAt ? ' (archived)' : ''}</b>,
              [vehicle.make, vehicle.model, vehicle.year, vehicle.name].filter(Boolean).join(' · ') || <span className="muted">No details</span>,
              vehicle.speedLimitKmh ? `${vehicle.speedLimitKmh} km/h` : <span className="muted">Client default</span>,
              vehicle.deviceId ? <StatusPill tone="healthy">Tracker fitted</StatusPill> : <StatusPill tone="warning">No tracker</StatusPill>],
          }))}/>}</Loaded>
      </WorkspacePanel>
      <aside className="module-detail">
        <WorkspacePanel eyebrow="ACCESS" title="Users" action={<button className="text-button" onClick={() => setAddingUser(true)}><Plus/> Add user</button>}>
          <Loaded state={users}>{list => list.length === 0
            ? <Notice kind="empty" title="No users yet">Add an administrator so the client can sign in.</Notice>
            : <div className="event-list">{list.map(user => <div key={user.id} className="event-row">
                <div className="event-main"><b>{user.displayName}</b><small>{user.email} · {ROLE_SHORT[user.role]} · last sign-in {formatDateTime(user.lastLoginAt).toLowerCase()}</small></div>
                {user.status === 'DISABLED' && <StatusPill tone="neutral">Disabled</StatusPill>}
              </div>)}</div>}</Loaded>
        </WorkspacePanel>
        <RulesPanel tenant={tenant}/>
        <ReportingPanel tenant={tenant}/>
        <WorkspacePanel eyebrow="STATUS" title={suspended ? 'Suspended' : 'Active'} meta={suspended ? 'Users cannot sign in' : 'Users can sign in'}>
          <div className="panel-body">
            <ErrorLine message={status.error}/>
            <button className={`secondary-button ${suspended ? '' : 'danger-button'}`} disabled={status.busy} onClick={() => void toggle()}>{suspended ? 'Reactivate client' : 'Suspend client'}</button>
          </div>
        </WorkspacePanel>
      </aside>
    </section>
    {addingUser && <UserForm path={`${base}/users`} onClose={() => setAddingUser(false)} onSaved={() => { setAddingUser(false); users.reload(); }}/>}
    {addingVehicle && <ClientVehicleForm base={base} onClose={() => setAddingVehicle(false)} onSaved={() => { setAddingVehicle(false); vehicles.reload(); }}/>}
  </>;
}

const RULES: { key: string; label: string; hint: string; min: number; max: number }[] = [
  { key: 'defaultSpeedLimitKmh', label: 'Default speed limit (km/h)', hint: 'For vehicles without their own limit. Default 100.', min: 10, max: 200 },
  { key: 'tripEndIgnitionOffS', label: 'Trip ends after ignition off for (s)', hint: 'Default 300.', min: 30, max: 3600 },
  { key: 'tripGapS', label: 'Trip ends after silence of (s)', hint: 'Default 3,600.', min: 600, max: 86400 },
  { key: 'tripMinDistanceM', label: 'Shortest trip kept (m)', hint: 'Default 500.', min: 0, max: 50000 },
  { key: 'tripMinDurationS', label: 'Briefest trip kept (s)', hint: 'Default 300.', min: 0, max: 3600 },
];

function RulesPanel({ tenant }: { tenant: Tenant }) {
  const settings = useLoad(() => api.get<TenantSettings>(`/platform/tenants/${tenant.id}/settings`), [tenant.id]);
  const [form, setForm] = useState<Record<string, string>>({});
  const [reprocess, setReprocess] = useState(false);
  const [saved, setSaved] = useState(false);
  const action = useAction();
  useEffect(() => {
    if (settings.data) setForm(Object.fromEntries(RULES.map(rule => [rule.key, settings.data![rule.key]?.toString() ?? ''])));
  }, [settings.data]);
  const save = async () => {
    const body = Object.fromEntries(RULES.map(rule => [rule.key, form[rule.key] ? Number(form[rule.key]) : null]));
    setSaved(false);
    if (await action.run(() => api.put(`/platform/tenants/${tenant.id}/settings${reprocess ? '?reprocess=true' : ''}`, body))) { setSaved(true); settings.reload(); }
  };
  return <WorkspacePanel eyebrow="PROCESSING" title="Trip rules and speed limit" meta="Empty fields use the default">
    <Loaded state={settings}>{() => <div className="panel-body">
      <div className="form-grid single">{RULES.map(rule => <Field key={rule.key} label={rule.label} hint={rule.hint}>
        <input type="number" min={rule.min} max={rule.max} value={form[rule.key] ?? ''} onChange={event => { setSaved(false); setForm(current => ({ ...current, [rule.key]: event.target.value })); }}/>
      </Field>)}</div>
      <label className="check-field"><input type="checkbox" checked={reprocess} onChange={event => setReprocess(event.target.checked)}/>
        <span>Also apply to past trips and events (derives them again)</span></label>
      <ErrorLine message={action.error}/>
      {saved && <p className="form-ok" role="status">Saved{reprocess ? '; past trips are being derived again' : ''}.</p>}
      <button className="primary secondary-button" disabled={action.busy} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save rules'}</button>
    </div>}</Loaded>
  </WorkspacePanel>;
}

/** The time zone the client's report days are counted in, and whether its report figures may go to the AI provider. */
function ReportingPanel({ tenant }: { tenant: Tenant }) {
  const path = `/platform/tenants/${tenant.id}/reporting`;
  const reporting = useLoad(() => api.get<TenantReporting>(path), [tenant.id]);
  const [timezone, setTimezone] = useState('');
  const [aiReports, setAiReports] = useState(false);
  const [saved, setSaved] = useState(false);
  const action = useAction();
  useEffect(() => {
    if (reporting.data) { setTimezone(reporting.data.timezone); setAiReports(reporting.data.aiReports); }
  }, [reporting.data]);
  const save = async () => {
    setSaved(false);
    if (await action.run(() => api.put(path, { timezone: timezone.trim(), aiReports }))) { setSaved(true); reporting.reload(); }
  };
  return <WorkspacePanel eyebrow="REPORTS" title="Report days and AI summaries" meta="Changing the time zone adds every day up again">
    <Loaded state={reporting}>{() => <div className="panel-body">
      <Field label="Time zone" hint="A region name, for example Africa/Harare or Africa/Johannesburg">
        <input value={timezone} maxLength={60} onChange={event => { setSaved(false); setTimezone(event.target.value); }}/>
      </Field>
      <label className="check-field"><input type="checkbox" checked={aiReports} onChange={event => { setSaved(false); setAiReports(event.target.checked); }}/>
        <span>Allow AI summaries of this client's reports (sends report figures, not positions or driver names, to the AI provider)</span></label>
      <ErrorLine message={action.error}/>
      {saved && <p className="form-ok" role="status">Saved.</p>}
      <button className="primary secondary-button" disabled={action.busy || !timezone.trim()} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save'}</button>
    </div>}</Loaded>
  </WorkspacePanel>;
}

function ClientVehicleForm({ base, onClose, onSaved }: { base: string; onClose: () => void; onSaved: () => void }) {
  const [form, setForm] = useState({ regNo: '', name: '', make: '', model: '', year: '', speedLimitKmh: '' });
  const action = useAction();
  const set = (key: keyof typeof form) => (event: { target: { value: string } }) => setForm(current => ({ ...current, [key]: event.target.value }));
  const save = () => action.run(() => api.post(`${base}/vehicles`, {
    regNo: form.regNo, name: form.name || null, make: form.make || null, model: form.model || null,
    year: form.year ? Number(form.year) : null, speedLimitKmh: form.speedLimitKmh ? Number(form.speedLimitKmh) : null,
  })).then(ok => { if (ok) onSaved(); });
  return <Dialog title="Add vehicle" onClose={onClose}
    footer={<><button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !form.regNo.trim()} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save'}</button></>}>
    <div className="form-grid">
      <Field label="Registration number"><input value={form.regNo} maxLength={20} onChange={set('regNo')} autoFocus/></Field>
      <Field label="Name" hint="Optional"><input value={form.name} maxLength={100} onChange={set('name')}/></Field>
      <Field label="Make"><input value={form.make} maxLength={60} onChange={set('make')}/></Field>
      <Field label="Model"><input value={form.model} maxLength={60} onChange={set('model')}/></Field>
      <Field label="Year"><input type="number" min={1950} max={2100} value={form.year} onChange={set('year')}/></Field>
      <Field label="Speed limit (km/h)" hint="Empty uses the client's default"><input type="number" min={10} max={200} value={form.speedLimitKmh} onChange={set('speedLimitKmh')}/></Field>
    </div>
    <ErrorLine message={action.error}/>
  </Dialog>;
}
