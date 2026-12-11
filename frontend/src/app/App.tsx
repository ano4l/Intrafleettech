import { useEffect, useState } from 'react';
import { restoreSession } from '../api/client';
import type { Role } from '../api/types';
import { Shell } from '../components/Shell';
import { Notice } from '../components/ModulePrimitives';
import { Login } from '../features/auth/Login';
import { Dashboard } from '../features/dashboard/Dashboard';
import { FleetView } from '../features/fleet/FleetView';
import { VehicleDetail } from '../features/vehicle/VehicleDetail';
import { Trips } from '../features/trips/Trips';
import { Drivers } from '../features/drivers/Drivers';
import { Events } from '../features/events/Events';
import { Alerts } from '../features/alerts/Alerts';
import { Sites } from '../features/sites/Sites';
import { Reports } from '../features/reports/Reports';
import { Users } from '../features/users/Users';
import { Clients } from '../features/platform/Clients';
import { Devices } from '../features/platform/Devices';
import { LiveFleet, useLive, useSession } from './state';

export type Page = 'dashboard' | 'vehicles' | 'detail' | 'trips' | 'drivers' | 'events' | 'alerts' | 'sites' | 'reports' | 'users' | 'clients' | 'devices';
export type Navigate = (page: Page, id?: number) => void;

const clientPages: Page[] = ['dashboard', 'vehicles', 'trips', 'drivers', 'events', 'alerts', 'sites', 'reports', 'users'];
const staffPages: Page[] = ['clients', 'devices'];

type Location = { page: Page; id?: number };

function read(role: Role): Location {
  const staff = role === 'PLATFORM_ADMIN';
  const [first, second] = location.pathname.split('/').filter(Boolean);
  const id = second && /^\d+$/.test(second) ? Number(second) : undefined;
  if (staff) return { page: staffPages.includes(first as Page) ? (first as Page) : 'clients', id };
  if (first === 'vehicles' && id !== undefined) return { page: 'detail', id };
  if (first === 'users' && role !== 'TENANT_ADMIN') return { page: 'dashboard' };
  return { page: clientPages.includes(first as Page) ? (first as Page) : 'dashboard', id };
}

const path = ({ page, id }: Location) =>
  page === 'detail' ? `/vehicles/${id}` : id !== undefined ? `/${page}/${id}` : `/${page}`;

export default function App() {
  const session = useSession();
  useEffect(() => { void restoreSession(); }, []);
  if (!session.ready) return <div className="boot"><Notice kind="loading" title="Starting…"/></div>;
  if (!session.user) return <Login/>;
  return session.user.role === 'PLATFORM_ADMIN'
    ? <Workspace key={session.user.id} role={session.user.role}/>
    : <LiveFleet user={session.user}><Workspace key={session.user.id} role={session.user.role}/></LiveFleet>;
}

function Workspace({ role }: { role: Role }) {
  const user = useSession().user!;
  const live = useLive();
  const [at, setAt] = useState<Location>(() => read(role));
  const [fleetQuery, setFleetQuery] = useState('');

  useEffect(() => {
    const onPop = () => setAt(read(role));
    addEventListener('popstate', onPop);
    return () => removeEventListener('popstate', onPop);
  }, [role]);

  const navigate: Navigate = (page, id) => {
    const next = { page, id };
    setAt(next);
    if (path(next) !== location.pathname) history.pushState({}, '', path(next));
    window.scrollTo({ top: 0 });
  };
  const search = (value: string) => { setFleetQuery(value); if (value.trim()) navigate('vehicles'); };
  const title = at.page === 'detail' && at.id !== undefined ? live.byId.get(at.id)?.regNo : undefined;

  return <Shell user={user} page={at.page} title={title} onNavigate={navigate} onSearch={search}>
    {at.page === 'dashboard' && <Dashboard onNavigate={navigate}/>}
    {at.page === 'vehicles' && <FleetView query={fleetQuery} onQueryChange={setFleetQuery} onNavigate={navigate}/>}
    {at.page === 'detail' && at.id !== undefined && <VehicleDetail key={at.id} vehicleId={at.id} onNavigate={navigate}/>}
    {at.page === 'trips' && <Trips selectedId={at.id} onNavigate={navigate}/>}
    {at.page === 'drivers' && <Drivers onNavigate={navigate}/>}
    {at.page === 'events' && <Events onNavigate={navigate}/>}
    {at.page === 'alerts' && <Alerts onNavigate={navigate}/>}
    {at.page === 'sites' && <Sites selectedId={at.id} onNavigate={navigate}/>}
    {at.page === 'reports' && <Reports onNavigate={navigate}/>}
    {at.page === 'users' && <Users/>}
    {at.page === 'clients' && <Clients selectedId={at.id} onNavigate={navigate}/>}
    {at.page === 'devices' && <Devices selectedId={at.id} onNavigate={navigate}/>}
  </Shell>;
}
