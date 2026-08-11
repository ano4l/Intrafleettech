import { useState, type ReactNode } from 'react';
import { Bell, ChartNoAxesCombined, ChevronRight, FileText, Fuel, LayoutDashboard, Menu, MoreHorizontal, Route, Search, Sparkles, Truck, Users, Wrench, X } from 'lucide-react';
import type { Page } from '../app/App';
import { StatusStrip } from './ControlCenter';

const nav: [string, typeof LayoutDashboard, Page][] = [['Overview', LayoutDashboard, 'dashboard'], ['Live fleet', Truck, 'vehicles'], ['Drivers', Users, 'drivers'], ['Routes', Route, 'routes'], ['Maintenance', Wrench, 'maintenance'], ['Fuel & energy', Fuel, 'fuel'], ['Analytics', ChartNoAxesCombined, 'analytics'], ['Reports', FileText, 'reports'], ['AI insights', Sparkles, 'insights']];
const titles: Partial<Record<Page,string>> = {dashboard:'Command center',vehicles:'Live fleet',drivers:'Driver safety',routes:'Route control',maintenance:'Maintenance planning',fuel:'Fuel & energy',analytics:'Performance analytics',reports:'Reports',insights:'AI insights'};

export function Shell({ page, vehicleId, onNavigate, onSearch, children }: { page: Page; vehicleId: string; onNavigate: (page: Page, id?: string) => void; onSearch: (value: string) => void; children: ReactNode }) {
  const [drawerOpen, setDrawerOpen] = useState(false); const [noticesOpen, setNoticesOpen] = useState(false);
  const title = page === 'detail' ? vehicleId : titles[page];
  const navigate = (target: Page) => { setDrawerOpen(false); onNavigate(target); };
  return <div className="app"><aside className={drawerOpen ? 'open' : ''} aria-label="Primary navigation">
    <div className="brand"><div className="brand-mark" aria-hidden="true">IV</div><div><strong>Fourth Pillar</strong><small>FLEET INTELLIGENCE</small></div><button className="close icon-button" onClick={() => setDrawerOpen(false)} aria-label="Close navigation"><X/></button></div>
    <div className="tenant"><span>FP</span><div><b>Fourth Pillar Logistics</b><small>South Africa · 6 depots</small></div></div>
    <nav><p>WORKSPACE</p>{nav.map(([label, Icon, target]) => { const active = page === target || (page === 'detail' && target === 'vehicles'); return <button key={label} className={active ? 'active' : ''} aria-current={active ? 'page' : undefined} onClick={() => navigate(target)}><Icon/><span>{label}</span>{label === 'Maintenance' && <em>3</em>}</button>; })}</nav>
    <div className="sync"><span className="live-dot"/><div><b>Netstar connected</b><small>184 / 188 units reporting</small></div><time>09:42</time></div>
    <div className="operator"><div className="avatar">NM</div><div><b>Nandi Maseko</b><small>Operations lead</small></div><MoreHorizontal/></div>
  </aside>{drawerOpen && <button className="scrim" onClick={() => setDrawerOpen(false)} aria-label="Close navigation"/>}<main>
    <StatusStrip/><header className="workspace-header"><button className="menu icon-button" onClick={() => setDrawerOpen(true)} aria-label="Open navigation"><Menu/></button><div className="breadcrumbs"><span>National operations</span><ChevronRight/><b>{title}</b></div><label className="global-search"><Search/><span className="sr-only">Global fleet search</span><input onKeyDown={e => { if (e.key === 'Enter') onSearch(e.currentTarget.value); }} placeholder="Search asset, driver, route or command"/><kbd>⌘ K</kbd></label><span className="freshness"><i/> Streaming <small>18 sec</small></span><button className="icon-button notification-button" onClick={() => setNoticesOpen(!noticesOpen)} aria-expanded={noticesOpen} aria-label="Notifications, 3 unread"><Bell/><i/></button>{noticesOpen && <div className="notification-popover" role="status"><b>Operational notifications</b><span>3 items require review · 1 critical SLA</span><button onClick={() => { setNoticesOpen(false); navigate('insights'); }}>Open findings queue</button></div>}</header>{children}</main></div>;
}
