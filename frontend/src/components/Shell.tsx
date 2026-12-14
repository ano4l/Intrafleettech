import { useState, type ReactNode } from 'react';
import {
  Bell, Building2, ChartNoAxesCombined, ChevronRight, FileText, Fuel, KeyRound, LayoutDashboard, LogOut, MapPin, Menu, Radio, Route, Search,
  Sparkles, TriangleAlert, Truck, UserCog, Users, Wrench, X,
} from 'lucide-react';
import type { Page } from '../app/App';
import { logout } from '../api/client';
import type { Role, User } from '../api/types';
import { useLive, useNow } from '../app/state';
import { formatAgo, initials } from '../lib/format';
import { PasswordForm } from '../features/auth/PasswordForm';
import { AlertsMenu } from './AlertsMenu';
import { StatusStrip } from './ControlCenter';

type NavItem = { label: string; icon: typeof LayoutDashboard; page: Page; roles?: Role[] };

const clientNav: NavItem[] = [
  { label: 'Overview', icon: LayoutDashboard, page: 'dashboard' },
  { label: 'Live fleet', icon: Truck, page: 'vehicles' },
  { label: 'Trips', icon: Route, page: 'trips' },
  { label: 'Drivers', icon: Users, page: 'drivers' },
  { label: 'Events', icon: TriangleAlert, page: 'events' },
  { label: 'Alerts', icon: Bell, page: 'alerts' },
  { label: 'Sites', icon: MapPin, page: 'sites' },
  { label: 'Reports', icon: FileText, page: 'reports' },
  { label: 'Users', icon: UserCog, page: 'users', roles: ['TENANT_ADMIN'] },
];
const staffNav: NavItem[] = [
  { label: 'Clients', icon: Building2, page: 'clients' },
  { label: 'Trackers', icon: Radio, page: 'devices' },
];
// Designed but not part of the pilot (progress.md P4-7): listed so the scope is visible, never opened with sample numbers.
const parked: [string, typeof LayoutDashboard][] = [
  ['Maintenance', Wrench], ['Fuel & energy', Fuel], ['Analytics', ChartNoAxesCombined], ['AI assistant', Sparkles],
];

const titles: Record<Page, string> = {
  dashboard: 'Overview', vehicles: 'Live fleet', detail: 'Vehicle', trips: 'Trips', drivers: 'Drivers', events: 'Events', alerts: 'Alerts',
  sites: 'Sites', reports: 'Reports', users: 'Users', clients: 'Clients', devices: 'Trackers',
};
const roleLabel: Record<Role, string> = {
  PLATFORM_ADMIN: 'Intrafleettech staff', TENANT_ADMIN: 'Administrator', DISPATCHER: 'Dispatcher', VIEWER: 'Viewer',
};

export function Shell({ user, page, title, onNavigate, onSearch, children }: {
  user: User; page: Page; title?: string; onNavigate: (page: Page, id?: number) => void; onSearch: (value: string) => void; children: ReactNode;
}) {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [changingPassword, setChangingPassword] = useState(false);
  const live = useLive();
  const now = useNow(10_000);
  const staff = user.role === 'PLATFORM_ADMIN';
  const items = (staff ? staffNav : clientNav).filter(item => !item.roles || item.roles.includes(user.role));
  const navigate = (target: Page) => { setDrawerOpen(false); onNavigate(target); };
  const summary = live.summary;
  const reporting = summary ? summary.withTracker - summary.offline - summary.noData : null;
  const open = summary?.unacknowledgedEvents ?? 0;
  const streamText = live.stream === 'live' ? 'Live stream connected' : live.stream === 'retrying' ? 'Reconnecting…' : 'Connecting…';

  return <div className="app">
    <aside className={drawerOpen ? 'open' : ''} aria-label="Primary navigation">
      <div className="brand">
        <div className="brand-mark" aria-hidden="true">IF</div>
        <div><strong>Intrafleettech</strong><small>FLEET TRACKING</small></div>
        <button className="close icon-button" onClick={() => setDrawerOpen(false)} aria-label="Close navigation"><X/></button>
      </div>
      <div className="tenant">
        <span>{initials(staff ? 'Intrafleettech' : user.tenantName ?? '?')}</span>
        <div>
          <b>{staff ? 'Intrafleettech' : user.tenantName}</b>
          <small>{staff ? 'Platform administration' : summary ? `${summary.vehicles} vehicles · ${summary.withTracker} with a tracker` : 'Loading fleet…'}</small>
        </div>
      </div>
      <nav>
        <p>{staff ? 'PLATFORM' : 'WORKSPACE'}</p>
        {items.map(({ label, icon: Icon, page: target }) => {
          const active = page === target || (page === 'detail' && target === 'vehicles');
          return <button key={label} className={active ? 'active' : ''} aria-current={active ? 'page' : undefined} onClick={() => navigate(target)}>
            <Icon/><span>{label}</span>{target === 'events' && open > 0 && <em>{open}</em>}
            {target === 'alerts' && live.alerts.count > 0 && <em>{live.alerts.count > 99 ? '99+' : live.alerts.count}</em>}
          </button>;
        })}
        {!staff && <>
          <p>NOT IN PILOT</p>
          {parked.map(([label, Icon]) => <button key={label} className="parked" disabled title="Not part of the pilot">
            <Icon/><span>{label}</span>
          </button>)}
        </>}
      </nav>
      {!staff && <div className="sync">
        <span className={`live-dot ${live.stream === 'live' ? '' : 'stale'}`}/>
        <div><b>{streamText}</b><small>{reporting == null ? 'Loading…' : `${reporting} / ${summary!.withTracker} trackers reporting`}</small></div>
      </div>}
      <div className="operator">
        <div className="avatar">{initials(user.displayName)}</div>
        <div title={user.displayName}><b>{user.displayName}</b><small>{roleLabel[user.role]}</small></div>
        <button className="icon-button change-password" onClick={() => { setDrawerOpen(false); setChangingPassword(true); }} aria-label="Change your password" title="Change your password"><KeyRound/></button>
        <button className="icon-button sign-out" onClick={() => void logout()} aria-label="Sign out" title="Sign out"><LogOut/></button>
      </div>
    </aside>
    {drawerOpen && <button className="scrim" onClick={() => setDrawerOpen(false)} aria-label="Close navigation"/>}
    <main>
      <StatusStrip staff={staff}/>
      <header className="workspace-header">
        <button className="menu icon-button" onClick={() => setDrawerOpen(true)} aria-label="Open navigation"><Menu/></button>
        <div className="breadcrumbs"><span>{staff ? 'Platform' : user.tenantName}</span><ChevronRight/><b>{title ?? titles[page]}</b></div>
        {!staff && <label className="global-search">
          <Search/><span className="sr-only">Search vehicles</span>
          <input onKeyDown={event => { if (event.key === 'Enter') onSearch(event.currentTarget.value); }} placeholder="Search registration, vehicle or driver"/>
        </label>}
        {!staff && <span className="freshness"><i className={live.stream === 'live' ? '' : 'stale'}/> {live.stream === 'live' ? 'Live' : 'Offline'}
          <small>{live.updatedAt ? `updated ${formatAgo(new Date(live.updatedAt).toISOString(), now)}` : 'waiting for data'}</small></span>}
        {!staff && <AlertsMenu onNavigate={onNavigate}/>}
      </header>
      {children}
    </main>
    {changingPassword && <PasswordForm onClose={() => setChangingPassword(false)}/>}
  </div>;
}
