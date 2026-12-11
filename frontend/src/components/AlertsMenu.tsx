import { useEffect, useRef, useState } from 'react';
import { Bell } from 'lucide-react';
import { api } from '../api/client';
import type { AlertPage, FleetAlert } from '../api/types';
import type { Page } from '../app/App';
import { useLive, useNow } from '../app/state';
import { alertText, alertTone, count, formatAgo } from '../lib/format';
import { Notice } from './ModulePrimitives';

/** Where an alert leads: its site, or else its vehicle. */
export function alertTarget(alert: FleetAlert): [Page, number] | null {
  if (alert.geofenceId != null && (alert.kind === 'SITE_ARRIVAL' || alert.kind === 'SITE_DEPARTURE')) return ['sites', alert.geofenceId];
  return alert.vehicleId != null ? ['detail', alert.vehicleId] : null;
}

/**
 * The bell: how many alerts this user has not seen, and the newest ones on a click. Opening the list marks what
 * it shows as seen; the ones that were new stay highlighted until it is closed.
 */
export function AlertsMenu({ onNavigate }: { onNavigate: (page: Page, id?: number) => void }) {
  const live = useLive();
  const now = useNow(30_000);
  const [open, setOpen] = useState(false);
  const [page, setPage] = useState<AlertPage | null>(null);
  const [failed, setFailed] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const unread = live.alerts.count;
  const { refreshAlerts, alertsVersion } = live;

  // Loaded when opened, and again if something new arrives while it is open.
  useEffect(() => {
    if (!open) return;
    let current = true;
    api.get<AlertPage>('/alerts?limit=12').then(
      async value => {
        if (!current) return;
        setPage(previous => {
          // What was new when the list was opened stays marked while it is open.
          const wasNew = new Set(previous?.items.filter(item => item.unread).map(item => item.id));
          return { ...value, items: value.items.map(item => (wasNew.has(item.id) ? { ...item, unread: true } : item)) };
        });
        setFailed(false);
        if (value.unread > 0 && value.items.length > 0) {
          await api.post('/alerts/seen', { upTo: value.items[0]!.id }).catch(() => undefined);
          refreshAlerts();
        }
      },
      () => current && setFailed(true),
    );
    return () => { current = false; };
  }, [open, alertsVersion, refreshAlerts]);

  useEffect(() => {
    if (!open) return;
    const onDown = (event: MouseEvent) => { if (!root.current?.contains(event.target as Node)) setOpen(false); };
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') setOpen(false); };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  const go = (target: Page, id?: number) => { setOpen(false); setPage(null); onNavigate(target, id); };
  const label = unread > 0 ? `${count(unread, 'new alert')}` : 'Alerts';

  return <div className="alerts-menu" ref={root}>
    <button className="icon-button notification-button" aria-haspopup="true" aria-expanded={open} aria-label={label} title={label}
      onClick={() => { setOpen(value => !value); if (open) setPage(null); }}>
      <Bell/>{unread > 0 && <em>{unread > 99 ? '99+' : unread}</em>}
    </button>
    {open && <div className="alerts-pop" role="dialog" aria-label="Latest alerts">
      <header><b>Alerts</b><small>Newest first</small></header>
      {failed ? <Notice kind="error" title="The alerts could not be loaded"/>
        : !page ? <Notice kind="loading" title="Loading…"/>
        : page.items.length === 0 ? <Notice kind="empty" title="Nothing to tell yet">Alerts appear here when something your rules ask about happens.</Notice>
        : <div className="event-list">{page.items.map(alert => {
            const text = alertText(alert);
            const target = alertTarget(alert);
            return <div key={alert.id} className={`event-row alert-row ${alert.unread ? 'new' : ''}`}>
              <i className={`alert-dot ${alertTone(alert.kind)}`} aria-hidden="true"/>
              <button className="event-main" disabled={!target} onClick={() => target && go(target[0], target[1])}>
                <b>{text.title}</b>
                <small>{[text.detail, formatAgo(alert.occurredAt, now)].filter(Boolean).join(' · ')}</small>
              </button>
              {alert.unread && <span className="sr-only">New</span>}
            </div>;
          })}</div>}
      <footer><button className="text-button" onClick={() => go('alerts')}>All alerts and rules</button></footer>
    </div>}
  </div>;
}
