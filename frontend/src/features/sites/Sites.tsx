import { useState } from 'react';
import { Pencil, Plus, Trash2, Undo2 } from 'lucide-react';
import { api, query } from '../../api/client';
import type { Site, SiteCategory, SiteRequest, SiteShape, SiteVisit } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLive, useLoad, useSession } from '../../app/state';
import { SiteMap, type Draft } from '../../components/SiteMap';
import { DataTable, ErrorLine, Field, KeyValues, Loaded, Notice, PageHeader, Segments, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { SITE_LABEL, count, formatDateTime, formatDay, formatDuration, secondsBetween } from '../../lib/format';

const CATEGORIES = Object.keys(SITE_LABEL) as SiteCategory[];
const BACKDATE_DAYS = 30;

type Editor = { id: number | null; name: string; category: SiteCategory; backdate: boolean; draft: Draft };

const blank = (): Editor => ({ id: null, name: '', category: 'DEPOT', backdate: true, draft: { shape: 'CIRCLE', center: null, radiusM: 200, points: [] } });

const edit = (site: Site): Editor => ({
  id: site.id, name: site.name, category: site.category, backdate: false,
  draft: {
    shape: site.shape,
    center: site.centerLat != null && site.centerLon != null ? [site.centerLat, site.centerLon] : null,
    radiusM: site.radiusM ?? 200,
    points: site.points ?? [],
  },
});

function size(site: Site): string {
  if (site.shape === 'CIRCLE') return `Circle, ${Math.round(site.radiusM ?? 0).toLocaleString('en-GB')} m radius`;
  return `Outline, ${site.points?.length ?? 0} corners`;
}

/**
 * Sites: the places a client names (depots, customers, borders). The platform records when each vehicle arrives
 * at and leaves a site, and names trips by the sites they ran between.
 */
export function Sites({ selectedId, onNavigate }: { selectedId?: number; onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const editable = canEdit(user.role);
  const sites = useLoad(() => api.get<Site[]>('/geofences'), []);
  const [editor, setEditor] = useState<Editor | null>(null);
  const save = useAction();
  const remove = useAction();
  const selected = sites.data?.find(site => site.id === selectedId) ?? null;
  const visits = useLoad(
    () => api.get<SiteVisit[]>(`/geofences/visits${query({ geofenceId: selected?.id, limit: selected ? 50 : 25 })}`),
    [selected?.id, sites.data?.length],
  );
  const inside = sites.data?.reduce((sum, site) => sum + site.insideNow, 0) ?? 0;

  const setDraft = (change: Partial<Draft>) => setEditor(current => current && { ...current, draft: { ...current.draft, ...change } });
  const pick = (lat: number, lon: number) => {
    const point: [number, number] = [Number(lat.toFixed(6)), Number(lon.toFixed(6))];
    setEditor(current => current && {
      ...current,
      draft: current.draft.shape === 'CIRCLE' ? { ...current.draft, center: point } : { ...current.draft, points: [...current.draft.points, point] },
    });
  };
  const complete = editor != null && editor.name.trim().length > 0
    && (editor.draft.shape === 'CIRCLE' ? editor.draft.center != null && editor.draft.radiusM >= 25 : editor.draft.points.length >= 3);

  const submit = async () => {
    if (!editor) return;
    const body: SiteRequest = {
      name: editor.name.trim(), category: editor.category, shape: editor.draft.shape,
      ...(editor.draft.shape === 'CIRCLE'
        ? { centerLat: editor.draft.center![0], centerLon: editor.draft.center![1], radiusM: editor.draft.radiusM }
        : { points: editor.draft.points }),
      ...(editor.id == null && editor.backdate ? { applyFrom: new Date(Date.now() - BACKDATE_DAYS * 86_400_000).toISOString() } : {}),
    };
    let saved: Site | undefined;
    const ok = await save.run(async () => {
      saved = editor.id == null ? await api.post<Site>('/geofences', body) : await api.put<Site>(`/geofences/${editor.id}`, body);
    });
    if (ok) {
      setEditor(null);
      sites.reload();
      if (saved) onNavigate('sites', saved.id);
    }
  };
  const discard = async (site: Site) => {
    if (!confirm(`Remove ${site.name}? Visits recorded so far are kept; no new ones are recorded.`)) return;
    if (await remove.run(() => api.del(`/geofences/${site.id}`))) {
      onNavigate('sites');
      sites.reload();
    }
  };

  return <div className="content reveal module-page">
    <PageHeader eyebrow="SITES" title="Sites"
      summary={sites.data ? <><b>{count(sites.data.length, 'site')}</b> · {count(inside, 'vehicle')} at a site now</> : 'Loading sites…'}
      actions={editable && !editor && <button className="primary secondary-button" onClick={() => { save.clearError(); setEditor(blank()); }}><Plus/> New site</button>}
      onRefresh={() => { sites.reload(); visits.reload(); }} refreshing={sites.loading}/>

    <section className="module-layout">
      <WorkspacePanel className="module-primary" eyebrow="MAP" title={editor ? (editor.id == null ? 'Drawing a new site' : `Changing ${editor.name}`) : 'Your sites and the fleet'}
        meta={editor ? 'Other sites are shown faded' : 'Each truck is a vehicle at its last position, in the colour of its status'}>
        <SiteMap label="Map of sites" sites={sites.data ?? []} vehicles={live.vehicles} selectedId={editor ? editor.id : selected?.id ?? null}
          onSelect={id => onNavigate('sites', id)} draft={editor?.draft ?? null} onPick={pick}/>
        <Loaded state={sites}>{list => <DataTable label="Sites" selected={selected?.id ?? null}
          headers={['Site', 'Kind', 'Shape', 'There now']}
          onSelect={id => { if (!editor) onNavigate('sites', Number(id)); }}
          empty={<Notice kind="empty" title="No sites yet">{editable
            ? 'Draw your depot first: choose "New site", click the map and give it a name. Arrivals and departures are recorded from then on.'
            : 'An administrator or dispatcher can add the places your fleet works from.'}</Notice>}
          rows={list.map(site => ({
            id: site.id,
            cells: [<b>{site.name}</b>, SITE_LABEL[site.category], size(site),
              site.insideNow > 0 ? <StatusPill tone="blue">{count(site.insideNow, 'vehicle')}</StatusPill> : <span className="muted">None</span>],
          }))}/>}</Loaded>
      </WorkspacePanel>

      <aside className="module-detail">
        {editor ? <WorkspacePanel eyebrow={editor.id == null ? 'NEW SITE' : 'CHANGE SITE'} title={editor.name.trim() || 'Unnamed site'}>
          <div className="panel-body">
            <div className="form-grid single">
              <Field label="Name"><input value={editor.name} maxLength={80} autoFocus
                onChange={event => setEditor(current => current && { ...current, name: event.target.value })}/></Field>
              <Field label="Kind of place"><select value={editor.category}
                onChange={event => setEditor(current => current && { ...current, category: event.target.value as SiteCategory })}>
                {CATEGORIES.map(category => <option key={category} value={category}>{SITE_LABEL[category]}</option>)}
              </select></Field>
            </div>
            <Segments<SiteShape> label="Shape" value={editor.draft.shape} onChange={shape => setDraft({ shape })}
              items={[{ value: 'CIRCLE', label: 'Circle' }, { value: 'POLYGON', label: 'Outline' }]}/>
            {editor.draft.shape === 'CIRCLE'
              ? <Field label="Radius (m)" hint={editor.draft.center ? 'Between 25 m and 100 km' : 'Click the map to place the centre'}>
                  <input type="number" min={25} max={100000} step={25} value={editor.draft.radiusM}
                    onChange={event => setDraft({ radiusM: Math.max(0, Number(event.target.value) || 0) })}/>
                </Field>
              : <div className="draw-tools">
                  <span>{count(editor.draft.points.length, 'corner')}</span>
                  <button className="text-button" disabled={editor.draft.points.length === 0}
                    onClick={() => setDraft({ points: editor.draft.points.slice(0, -1) })}><Undo2/> Undo last corner</button>
                  <button className="text-button" disabled={editor.draft.points.length === 0} onClick={() => setDraft({ points: [] })}>Start again</button>
                </div>}
            {editor.id == null
              ? <label className="check-field"><input type="checkbox" checked={editor.backdate}
                  onChange={event => setEditor(current => current && { ...current, backdate: event.target.checked })}/>
                  <span>Also find visits in the last {BACKDATE_DAYS} days</span></label>
              : <p className="footnote flush">Changing the shape works the site's visits out again from the day it was added.</p>}
            <ErrorLine message={save.error}/>
            <div className="button-row">
              <button className="primary secondary-button" disabled={save.busy || !complete} onClick={() => void submit()}>{save.busy ? 'Saving…' : 'Save site'}</button>
              <button className="secondary-button" disabled={save.busy} onClick={() => setEditor(null)}>Cancel</button>
            </div>
          </div>
        </WorkspacePanel>
        : selected ? <WorkspacePanel eyebrow="SELECTED SITE" title={selected.name} meta={SITE_LABEL[selected.category]}
            action={<button className="text-button" onClick={() => onNavigate('sites')}>Show all</button>}>
            <KeyValues items={[
              ['Shape', size(selected)],
              ['Counting visits since', formatDay(selected.activeFrom)],
              ['There now', selected.insideNow > 0 ? count(selected.insideNow, 'vehicle') : 'No vehicle'],
            ]}/>
            {editable && <div className="panel-body">
              <ErrorLine message={remove.error}/>
              <div className="button-row">
                <button className="secondary-button" onClick={() => setEditor(edit(selected))}><Pencil/> Change</button>
                <button className="secondary-button danger-button" disabled={remove.busy} onClick={() => void discard(selected)}><Trash2/> Remove</button>
              </div>
            </div>}
          </WorkspacePanel>
        : null}

        <WorkspacePanel eyebrow="VISITS" title={selected ? `At ${selected.name}` : 'Latest arrivals'} meta="Newest first">
          <Loaded state={visits}>{list => list.length === 0
            ? <Notice kind="empty" title="No visits recorded">{sites.data?.length ? 'A visit starts when a vehicle reports twice in a row from inside a site.' : 'Visits appear once there is a site.'}</Notice>
            : <div className="event-list">{list.map(visit => <div key={visit.id} className="event-row">
                <div className="event-main">
                  <b>{visit.regNo}{selected ? '' : ` · ${visit.geofenceName}`}{visit.removed ? ' (removed site)' : ''}</b>
                  <small>Arrived {formatDateTime(visit.enterTime)} · {visit.exitTime
                    ? `left ${formatDateTime(visit.exitTime)} after ${formatDuration(secondsBetween(visit.enterTime, visit.exitTime))}`
                    : `still there, ${formatDuration(secondsBetween(visit.enterTime, new Date().toISOString()))} so far`}</small>
                </div>
                {!visit.exitTime && <StatusPill tone="blue">There now</StatusPill>}
                <button className="text-button" onClick={() => onNavigate('detail', visit.vehicleId)}>Open</button>
              </div>)}</div>}</Loaded>
        </WorkspacePanel>
      </aside>
    </section>
  </div>;
}
