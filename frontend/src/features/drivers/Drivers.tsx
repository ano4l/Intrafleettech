import { useMemo, useState } from 'react';
import { Plus, Search, Tag as TagIcon, Trash2 } from 'lucide-react';
import { api, query } from '../../api/client';
import type { Driver, Tag, Trip } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLive, useLoad, useSession } from '../../app/state';
import { DataTable, Dialog, ErrorLine, Field, Loaded, Notice, PageHeader, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { TripState } from '../dashboard/Dashboard';
import { count, formatDateTime, formatDistance, formatDuration, initials, secondsBetween } from '../../lib/format';

/** The driver roster, the tags that identify drivers, and each driver's trips. */
export function Drivers({ onNavigate }: { onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const editable = canEdit(user.role);
  const drivers = useLoad(() => api.get<Driver[]>('/drivers'), []);
  const tags = useLoad(() => api.get<Tag[]>('/tags'), []);
  const [search, setSearch] = useState('');
  const [selected, setSelected] = useState<number | null>(null);
  const [form, setForm] = useState<Driver | 'new' | null>(null);
  const [addingTag, setAddingTag] = useState(false);
  const action = useAction();
  const driver = drivers.data?.find(item => item.id === selected) ?? null;
  const trips = useLoad(() => (selected == null ? Promise.resolve([]) : api.get<Trip[]>(`/trips${query({ driverId: selected, limit: 20 })}`)), [selected]);
  const visible = useMemo(() => (drivers.data ?? []).filter(item => `${item.name} ${item.phone ?? ''} ${item.licenceNo ?? ''}`.toLowerCase().includes(search.trim().toLowerCase())), [drivers.data, search]);
  const unassigned = tags.data?.filter(tag => tag.driverId == null) ?? [];
  const tagsOf = (driverId: number) => tags.data?.filter(tag => tag.driverId === driverId) ?? [];
  const drivingNow = (driverId: number) => live.vehicles.find(vehicle => vehicle.driverId === driverId && vehicle.status !== 'OFFLINE');
  const assign = (tag: Tag, driverId: number | null) => action.run(async () => { await api.put(`/tags/${tag.id}/driver`, { driverId }); tags.reload(); trips.reload(); });

  return <div className="content reveal module-page">
    <PageHeader eyebrow="DRIVERS" title="Drivers and tags"
      summary={drivers.data && tags.data ? <><b>{count(drivers.data.length, 'driver')}</b> · {count(tags.data.length, 'tag')} · {unassigned.length} not assigned to a driver</> : 'Loading…'}
      actions={editable && <button className="primary secondary-button" onClick={() => setForm('new')}><Plus/> Add driver</button>}/>
    <ErrorLine message={action.error}/>

    <section className="module-layout">
      <WorkspacePanel className="module-primary" eyebrow="ROSTER" title="Drivers" meta="A driver is recognised by the tag presented at the start of a trip"
        action={<div className="module-search"><Search/><input aria-label="Search drivers" value={search} onChange={event => setSearch(event.target.value)} placeholder="Search name, phone or licence"/></div>}>
        <Loaded state={drivers}>{() => <DataTable label="Drivers" headers={['Driver', 'Phone', 'Licence', 'Tags', 'Now']} selected={selected} onSelect={id => setSelected(Number(id))}
          empty={<Notice kind="empty" title={search ? 'No matching drivers' : 'No drivers yet'}>{search ? 'Change the search.' : 'Add a driver, then give them a tag.'}</Notice>}
          rows={visible.map(item => {
            const vehicle = drivingNow(item.id);
            return {
              id: item.id,
              cells: [
                <span className="identity"><i>{initials(item.name)}</i><b>{item.name}</b></span>,
                item.phone ?? <span className="muted">Not recorded</span>,
                item.licenceNo ?? <span className="muted">Not recorded</span>,
                tagsOf(item.id).length ? <span className="mono">{tagsOf(item.id).map(tag => tag.tagId).join(', ')}</span> : <StatusPill tone="warning">No tag</StatusPill>,
                vehicle ? <StatusPill tone="blue">In {vehicle.regNo}</StatusPill> : <span className="muted">Not in a vehicle</span>,
              ],
            };
          })}/>}</Loaded>
      </WorkspacePanel>

      <aside className="module-detail">
        <WorkspacePanel eyebrow="TAGS WITHOUT A DRIVER" title="Unassigned tags" meta="A tag appears here the first time a tracker reads it"
          action={editable && <button className="text-button" onClick={() => setAddingTag(true)}><TagIcon/> Add tag</button>}>
          <Loaded state={tags}>{() => unassigned.length === 0 ? <Notice kind="empty" title="Every tag has a driver"/>
            : <div className="event-list">{unassigned.map(tag => <div key={tag.id} className="event-row">
                <div className="event-main"><b className="mono">{tag.tagId}</b><small>{tag.lastSeen ? `Last read ${formatDateTime(tag.lastSeen)}` : 'Not read by a tracker yet'}</small></div>
                {editable && <select aria-label={`Assign tag ${tag.tagId} to a driver`} value="" disabled={action.busy}
                  onChange={event => { if (event.target.value) void assign(tag, Number(event.target.value)); }}>
                  <option value="">Assign to…</option>
                  {drivers.data?.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
                </select>}
              </div>)}</div>}</Loaded>
        </WorkspacePanel>

        {driver && <WorkspacePanel eyebrow="SELECTED DRIVER" title={driver.name} meta={[driver.phone, driver.licenceNo].filter(Boolean).join(' · ') || undefined}
          action={editable && <button className="text-button" onClick={() => setForm(driver)}>Edit</button>}>
          <div className="event-list">
            {tagsOf(driver.id).length === 0 && <p className="footnote">No tag assigned: trips cannot be attributed to this driver yet.</p>}
            {tagsOf(driver.id).map(tag => <div key={tag.id} className="event-row">
              <div className="event-main"><b className="mono">{tag.tagId}</b><small>{tag.lastSeen ? `Last read ${formatDateTime(tag.lastSeen)}` : 'Not read by a tracker yet'}</small></div>
              {editable && <button className="secondary-button" disabled={action.busy} onClick={() => void assign(tag, null)}>Remove</button>}
            </div>)}
          </div>
        </WorkspacePanel>}
      </aside>
    </section>

    {driver && <WorkspacePanel eyebrow="TRIPS" title={`Trips driven by ${driver.name}`} meta="Last seven days, newest first">
      <Loaded state={trips}>{list => <DataTable label={`Trips driven by ${driver.name}`} headers={['Vehicle', 'Started', 'Duration', 'Distance', 'Top speed', 'State']}
        onSelect={id => onNavigate('trips', Number(id))}
        empty={<Notice kind="empty" title="No trips in the last seven days">Trips are attributed by the tag presented in the vehicle.</Notice>}
        rows={list.map(trip => ({
          id: trip.id,
          cells: [<b>{trip.regNo}</b>, formatDateTime(trip.startTime), formatDuration(secondsBetween(trip.startTime, trip.endTime)),
            formatDistance(trip.distanceM), `${Math.round(trip.maxSpeedKmh)} km/h`, <TripState trip={trip}/>],
        }))}/>}</Loaded>
    </WorkspacePanel>}

    {form && <DriverForm driver={form === 'new' ? undefined : form} onClose={() => setForm(null)}
      onSaved={saved => { setForm(null); drivers.reload(); tags.reload(); setSelected(saved?.id ?? null); }}/>}
    {addingTag && <TagForm drivers={drivers.data ?? []} onClose={() => setAddingTag(false)} onSaved={() => { setAddingTag(false); tags.reload(); }}/>}
  </div>;
}

function DriverForm({ driver, onClose, onSaved }: { driver?: Driver; onClose: () => void; onSaved: (driver: Driver | null) => void }) {
  const [name, setName] = useState(driver?.name ?? '');
  const [phone, setPhone] = useState(driver?.phone ?? '');
  const [licenceNo, setLicenceNo] = useState(driver?.licenceNo ?? '');
  const action = useAction();
  const save = async () => {
    const body = { name, phone: phone || null, licenceNo: licenceNo || null };
    let saved: Driver | undefined;
    if (await action.run(async () => { saved = driver ? await api.put<Driver>(`/drivers/${driver.id}`, body) : await api.post<Driver>('/drivers', body); })) onSaved(saved!);
  };
  const archive = async () => {
    if (driver && confirm(`Remove ${driver.name} from the roster? Past trips keep the name.`) && await action.run(() => api.del(`/drivers/${driver.id}`))) onSaved(null);
  };
  return <Dialog title={driver ? `Edit ${driver.name}` : 'Add driver'} onClose={onClose}
    footer={<>
      {driver && <button className="secondary-button danger-button" disabled={action.busy} onClick={() => void archive()}><Trash2/> Remove</button>}
      <button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !name.trim()} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save'}</button>
    </>}>
    <div className="form-grid">
      <Field label="Name"><input value={name} maxLength={100} onChange={event => setName(event.target.value)} autoFocus/></Field>
      <Field label="Phone"><input value={phone} maxLength={30} onChange={event => setPhone(event.target.value)}/></Field>
      <Field label="Licence number"><input value={licenceNo} maxLength={40} onChange={event => setLicenceNo(event.target.value)}/></Field>
    </div>
    <ErrorLine message={action.error}/>
  </Dialog>;
}

function TagForm({ drivers, onClose, onSaved }: { drivers: Driver[]; onClose: () => void; onSaved: () => void }) {
  const [tagId, setTagId] = useState('');
  const [driverId, setDriverId] = useState('');
  const action = useAction();
  const valid = /^[0-9a-fA-F]{16}$/.test(tagId);
  return <Dialog title="Add tag" onClose={onClose}
    footer={<><button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !valid}
        onClick={async () => { if (await action.run(() => api.post('/tags', { tagId, driverId: driverId ? Number(driverId) : null }))) onSaved(); }}>
        {action.busy ? 'Saving…' : 'Save'}</button></>}>
    <div className="form-grid">
      <Field label="Tag number" hint="16 characters, 0-9 and A-F, as printed on the tag"><input className="mono" value={tagId} maxLength={16} onChange={event => setTagId(event.target.value.toUpperCase())} autoFocus/></Field>
      <Field label="Driver" hint="Optional"><select value={driverId} onChange={event => setDriverId(event.target.value)}>
        <option value="">Not assigned yet</option>
        {drivers.map(driver => <option key={driver.id} value={driver.id}>{driver.name}</option>)}
      </select></Field>
    </div>
    <ErrorLine message={action.error}/>
  </Dialog>;
}
