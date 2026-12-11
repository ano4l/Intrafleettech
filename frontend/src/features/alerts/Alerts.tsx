import { useEffect, useState } from 'react';
import { Plus, Trash2 } from 'lucide-react';
import { api } from '../../api/client';
import type { AlertAudience, AlertKind, AlertPage, AlertRule, FleetAlert, Site } from '../../api/types';
import type { Navigate } from '../../app/App';
import { canEdit, useAction, useLive, useLoad, useSession } from '../../app/state';
import { alertTarget } from '../../components/AlertsMenu';
import { ErrorLine, Field, Loaded, Notice, PageHeader, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { ALERT_KINDS, ALERT_LABEL, AUDIENCE_LABEL, SITE_ALERTS, alertText, alertTone, count, formatDateTime, ruleText } from '../../lib/format';

const PAGE = 50;
const SHARED: AlertAudience[] = ['EVERYONE', 'DISPATCH', 'ADMINS'];

/**
 * What the client's rules have told this user, and the rules themselves. Administrators and dispatchers decide
 * what everyone is told; any user can add alerts for themselves only.
 */
export function Alerts({ onNavigate }: { onNavigate: Navigate }) {
  const user = useSession().user!;
  const live = useLive();
  const shared = canEdit(user.role);
  const { refreshAlerts, alertsVersion } = live;

  // ---- what happened
  const [older, setOlder] = useState<FleetAlert[]>([]);
  const [more, setMore] = useState(false);
  const [wasNew, setWasNew] = useState<Set<number>>(new Set());
  const first = useLoad(() => api.get<AlertPage>(`/alerts?limit=${PAGE}`), [alertsVersion]);
  const loadOlder = useAction();
  useEffect(() => {
    const page = first.data;
    if (!page) return;
    setMore(page.more);
    setOlder(current => current.filter(alert => !page.items.some(item => item.id === alert.id)));
    const fresh = page.items.filter(item => item.unread).map(item => item.id);
    if (fresh.length > 0) {
      // Seen from now on; what was new stays marked while the page is open.
      setWasNew(current => new Set([...current, ...fresh]));
      void api.post('/alerts/seen', { upTo: page.items[0]!.id }).then(refreshAlerts, () => undefined);
    }
  }, [first.data, refreshAlerts]);
  const items = [...(first.data?.items ?? []), ...older];
  const showOlder = () => loadOlder.run(async () => {
    const last = items[items.length - 1];
    if (!last) return;
    const page = await api.get<AlertPage>(`/alerts?limit=${PAGE}&before=${last.id}`);
    setOlder(current => [...current, ...page.items]);
    setMore(page.more);
  });

  // ---- the rules
  const rules = useLoad(() => api.get<AlertRule[]>('/alerts/rules'), []);
  const sites = useLoad(() => api.get<Site[]>('/geofences'), []);
  const change = useAction();
  const [kind, setKind] = useState<AlertKind>('SITE_ARRIVAL');
  const [siteId, setSiteId] = useState('');
  const [vehicleId, setVehicleId] = useState('');
  const [audience, setAudience] = useState<AlertAudience>(shared ? 'EVERYONE' : 'ME');
  const forSite = SITE_ALERTS.includes(kind);
  const add = async () => {
    const done = await change.run(() => api.post('/alerts/rules', {
      kind, audience, geofenceId: forSite && siteId ? Number(siteId) : null, vehicleId: vehicleId ? Number(vehicleId) : null,
    }));
    if (done) rules.reload();
  };
  const update = async (rule: AlertRule, body: { audience?: AlertAudience; enabled?: boolean }) => {
    if (await change.run(() => api.put(`/alerts/rules/${rule.id}`, body))) rules.reload();
  };
  const remove = async (rule: AlertRule) => {
    if (await change.run(() => api.del(`/alerts/rules/${rule.id}`))) rules.reload();
  };
  const mayChange = (rule: AlertRule) => rule.mine || shared;

  return <div className="content reveal module-page">
    <PageHeader eyebrow="ALERTS" title="Alerts"
      summary={first.data ? <>{wasNew.size > 0 ? <><b>{count(wasNew.size, 'new alert')}</b> · </> : null}{count(rules.data?.filter(rule => rule.enabled).length ?? 0, 'rule')} switched on</> : 'Loading alerts…'}
      onRefresh={() => { first.reload(); rules.reload(); }} refreshing={first.loading}/>

    <section className="module-layout">
      <WorkspacePanel className="module-primary" eyebrow="WHAT HAPPENED" title="Told to you, newest first"
        meta="Alerts are kept for 90 days. Everything the trackers reported is under Events.">
        <Loaded state={first}>{() => items.length === 0
          ? <Notice kind="empty" title="Nothing to tell yet">An alert appears when something a rule asks about happens. The rules are on the right.</Notice>
          : <>
            <div className="event-list">{items.map(alert => {
              const text = alertText(alert);
              const target = alertTarget(alert);
              return <div key={alert.id} className={`event-row alert-row ${wasNew.has(alert.id) ? 'new' : ''}`}>
                <i className={`alert-dot ${alertTone(alert.kind)}`} aria-hidden="true"/>
                <div className="event-main">
                  <b>{text.title}</b>
                  <small>{[text.detail, formatDateTime(alert.occurredAt)].filter(Boolean).join(' · ')}</small>
                </div>
                {wasNew.has(alert.id) && <StatusPill tone="blue">New</StatusPill>}
                {target && <button className="text-button" onClick={() => onNavigate(target[0], target[1])}>{target[0] === 'sites' ? 'Open site' : 'Open vehicle'}</button>}
              </div>;
            })}</div>
            {more && <div className="panel-body"><button className="secondary-button" disabled={loadOlder.busy} onClick={() => void showOlder()}>{loadOlder.busy ? 'Loading…' : 'Show older'}</button></div>}
            <ErrorLine message={loadOlder.error}/>
          </>}</Loaded>
      </WorkspacePanel>

      <aside className="module-detail">
        <WorkspacePanel eyebrow="RULES" title="What you are told about"
          meta={shared ? 'A rule counts from the moment it is made or switched on' : 'Shared rules are set by an administrator or dispatcher'}>
          <Loaded state={rules}>{list => list.length === 0
            ? <Notice kind="empty" title="No rules">Nothing is told until a rule asks for it.</Notice>
            : <div className="event-list">{list.map(rule => <div key={rule.id} className={`event-row rule-row ${rule.enabled ? '' : 'off'}`}>
                <label className="rule-switch" title={rule.enabled ? 'Switched on' : 'Switched off'}>
                  <input type="checkbox" checked={rule.enabled} disabled={!mayChange(rule) || change.busy}
                    onChange={event => void update(rule, { enabled: event.target.checked })}/>
                  <span className="sr-only">{rule.enabled ? 'Switched on' : 'Switched off'}: {ruleText(rule)}</span>
                </label>
                <div className="event-main">
                  <b>{ruleText(rule)}</b>
                  {rule.mine || !shared
                    ? <small>Told to: {AUDIENCE_LABEL[rule.audience].toLowerCase()}</small>
                    : <select aria-label={`Who is told: ${ruleText(rule)}`} value={rule.audience} disabled={change.busy}
                        onChange={event => void update(rule, { audience: event.target.value as AlertAudience })}>
                        {SHARED.map(item => <option key={item} value={item}>{AUDIENCE_LABEL[item]}</option>)}
                      </select>}
                </div>
                {mayChange(rule) && <button className="icon-button" disabled={change.busy} onClick={() => void remove(rule)}
                  aria-label={`Remove rule: ${ruleText(rule)}`} title="Remove rule"><Trash2/></button>}
              </div>)}</div>}</Loaded>
        </WorkspacePanel>

        <WorkspacePanel eyebrow="NEW RULE" title="Tell me when a vehicle…">
          <div className="panel-body">
            <div className="form-grid single">
              <Field label="What happens"><select value={kind} onChange={event => setKind(event.target.value as AlertKind)}>
                {ALERT_KINDS.map(item => <option key={item} value={item}>{ALERT_LABEL[item]}</option>)}
              </select></Field>
              {forSite && <Field label="Site" hint={sites.data?.length === 0 ? 'No sites yet: draw them under Sites' : undefined}>
                <select value={siteId} onChange={event => setSiteId(event.target.value)}>
                  <option value="">Any site</option>
                  {(sites.data ?? []).map(site => <option key={site.id} value={site.id}>{site.name}</option>)}
                </select></Field>}
              <Field label="Vehicle"><select value={vehicleId} onChange={event => setVehicleId(event.target.value)}>
                <option value="">Any vehicle</option>
                {live.vehicles.map(vehicle => <option key={vehicle.id} value={vehicle.id}>{vehicle.regNo}</option>)}
              </select></Field>
              <Field label="Who is told" hint={shared ? undefined : 'Alerts for other users are set by an administrator or dispatcher'}>
                <select value={audience} disabled={!shared} onChange={event => setAudience(event.target.value as AlertAudience)}>
                  {(shared ? [...SHARED, 'ME' as const] : ['ME' as const]).map(item => <option key={item} value={item}>{AUDIENCE_LABEL[item]}</option>)}
                </select></Field>
            </div>
            <ErrorLine message={change.error}/>
            <div className="button-row">
              <button className="primary secondary-button" disabled={change.busy} onClick={() => void add()}><Plus/> Add rule</button>
            </div>
          </div>
        </WorkspacePanel>
      </aside>
    </section>
  </div>;
}
