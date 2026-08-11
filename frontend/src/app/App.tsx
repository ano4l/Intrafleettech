import { useEffect, useMemo, useState } from 'react';
import { Shell } from '../components/Shell';
import { Dashboard } from '../features/dashboard/Dashboard';
import { FleetView } from '../features/fleet/FleetView';
import { VehicleDetail } from '../features/vehicle/VehicleDetail';
import { Drivers } from '../features/drivers/Drivers';
import { Routes } from '../features/routes/Routes';
import { Maintenance } from '../features/maintenance/Maintenance';
import { Fuel } from '../features/fuel/Fuel';
import { AnalyticsPage } from '../features/analytics/AnalyticsPage';
import { Reports } from '../features/reports/Reports';
import { Insights } from '../features/insights/Insights';

export type Page = 'dashboard' | 'vehicles' | 'detail' | 'drivers' | 'routes' | 'maintenance' | 'fuel' | 'analytics' | 'reports' | 'insights';
const primaryPages: Page[] = ['dashboard','vehicles','drivers','routes','maintenance','fuel','analytics','reports','insights'];

function routeFromPath(): { page: Page; vehicleId?: string } {
  const match = location.pathname.match(/^\/vehicles\/([^/]+)\/?$/);
  if (match) return { page: 'detail', vehicleId: decodeURIComponent(match[1]) };
  const segment = location.pathname.split('/').filter(Boolean)[0] as Page | undefined;
  return { page: segment && primaryPages.includes(segment) ? segment : 'dashboard' };
}

export default function App() {
  const initial = useMemo(routeFromPath, []);
  const [page, setPage] = useState<Page>(initial.page);
  const [vehicleId, setVehicleId] = useState(initial.vehicleId ?? 'FP-2847');
  const [fleetQuery, setFleetQuery] = useState('');
  useEffect(() => { const handler = () => { const next = routeFromPath(); setPage(next.page); if (next.vehicleId) setVehicleId(next.vehicleId); }; addEventListener('popstate', handler); return () => removeEventListener('popstate', handler); }, []);
  const navigate = (next: Page, id?: string) => { const selectedId = id ?? vehicleId; setPage(next); if (id) setVehicleId(id); history.pushState({}, '', next === 'detail' ? `/vehicles/${selectedId}` : `/${next}`); window.scrollTo({ top: 0, behavior: 'smooth' }); };
  const globalSearch = (value: string) => { setFleetQuery(value); if (value.trim()) navigate('vehicles'); };
  return <Shell page={page} vehicleId={vehicleId} onNavigate={navigate} onSearch={globalSearch}>
    {page === 'dashboard' && <Dashboard onNavigate={navigate}/>} 
    {page === 'vehicles' && <FleetView query={fleetQuery} onQueryChange={setFleetQuery} onNavigate={navigate}/>} 
    {page === 'detail' && <VehicleDetail vehicleId={vehicleId} onNavigate={navigate}/>} 
    {page === 'drivers' && <Drivers/>}{page === 'routes' && <Routes/>}{page === 'maintenance' && <Maintenance/>}
    {page === 'fuel' && <Fuel/>}{page === 'analytics' && <AnalyticsPage onNavigate={navigate}/>} 
    {page === 'reports' && <Reports/>}{page === 'insights' && <Insights/>}
  </Shell>;
}
