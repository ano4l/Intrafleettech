import { useEffect, useRef, useState } from 'react';
import L, { type Layer, type Map as LeafletMap } from 'leaflet';
import type { FleetEvent, LiveVehicle, PathPoint } from '../api/types';
import { EVENT_LABEL, STATUS_LABEL, eventEvidence, formatDateTime, formatSpeed } from '../lib/format';

// Tiles: set VITE_MAP_TILE_URL (and VITE_MAP_TILE_ATTRIBUTION) to the commercial provider chosen for production
// (progress.md decision O-5). The OpenStreetMap default is for development only: its tile servers are not for
// production traffic.
const TILE_URL: string = import.meta.env.VITE_MAP_TILE_URL || 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
const TILE_ATTRIBUTION: string = import.meta.env.VITE_MAP_TILE_ATTRIBUTION
  || '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors';
const ZIMBABWE: L.LatLngTuple = [-19.0, 29.8];

const escapeHtml = (text: string) => text.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]!);

type Props = {
  vehicles?: LiveVehicle[];
  /** A path to draw, oldest first, with its start and end marked. */
  path?: PathPoint[];
  /** Events to mark on the path (those with a position). */
  events?: FleetEvent[];
  selectedId?: number | null;
  onSelect?: (vehicleId: number) => void;
  /** Changes when the map should fit its content again (a different trip, a different vehicle). */
  fitKey?: string | number;
  tall?: boolean;
  label: string;
};

export function MapView({ vehicles = [], path, events = [], selectedId, onSelect, fitKey, tall = false, label }: Props) {
  const host = useRef<HTMLDivElement>(null);
  const mapRef = useRef<LeafletMap | null>(null);
  const layers = useRef<Layer[]>([]);
  const fitted = useRef<string | null>(null);
  const select = useRef(onSelect);
  select.current = onSelect;
  const [ready, setReady] = useState(false);
  const [tiles, setTiles] = useState<'loading' | 'ready' | 'error'>('loading');

  useEffect(() => {
    if (!host.current || mapRef.current) return;
    const map = L.map(host.current, { zoomControl: true, attributionControl: true, scrollWheelZoom: false }).setView(ZIMBABWE, 6);
    mapRef.current = map;
    map.attributionControl.setPrefix(false);
    let errors = 0;
    const tileLayer = L.tileLayer(TILE_URL, { maxZoom: 19, attribution: TILE_ATTRIBUTION }).addTo(map);
    tileLayer.once('tileload', () => setTiles('ready'));
    tileLayer.on('tileerror', () => { errors += 1; });
    const timeout = setTimeout(() => setTiles(state => (state === 'loading' ? 'error' : state)), 11_000);
    const observer = new ResizeObserver(() => map.invalidateSize({ pan: false }));
    observer.observe(host.current);
    setReady(true);
    return () => {
      clearTimeout(timeout);
      observer.disconnect();
      layers.current = [];
      map.remove();
      mapRef.current = null;
      void errors;
    };
  }, []);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    layers.current.forEach(layer => layer.remove());
    layers.current = [];
    const add = <T extends Layer>(layer: T): T => { layer.addTo(map); layers.current.push(layer); return layer; };
    const bounds = L.latLngBounds([]);

    if (path && path.length) {
      const line = path.map(point => [point.lat, point.lon] as L.LatLngTuple);
      add(L.polyline(line, { className: 'fp-route fp-route-live', color: '#244fc7', weight: 4, opacity: 0.9 }));
      line.forEach(point => bounds.extend(point));
      const first = path[0]!;
      const last = path[path.length - 1]!;
      add(L.circleMarker([first.lat, first.lon], { radius: 7, color: '#ffffff', weight: 2, fillColor: '#147a54', fillOpacity: 1 })
        .bindPopup(`<strong>Start</strong><span>${escapeHtml(formatDateTime(first.time))}</span>`));
      add(L.circleMarker([last.lat, last.lon], { radius: 7, color: '#ffffff', weight: 2, fillColor: '#172033', fillOpacity: 1 })
        .bindPopup(`<strong>End</strong><span>${escapeHtml(formatDateTime(last.time))}</span>`));
    }

    for (const event of events) {
      if (event.lat == null || event.lon == null) continue;
      const point: L.LatLngTuple = [event.lat, event.lon];
      add(L.circleMarker(point, { radius: 8, color: '#ffffff', weight: 2, fillColor: '#d43f55', fillOpacity: 1 })
        .bindPopup(`<strong>${escapeHtml(EVENT_LABEL[event.type])}</strong><span>${escapeHtml(formatDateTime(event.startTime))}<br>${escapeHtml(eventEvidence(event))}</span>`));
      bounds.extend(point);
    }

    for (const vehicle of vehicles) {
      if (vehicle.lat == null || vehicle.lon == null) continue;
      const point: L.LatLngTuple = [vehicle.lat, vehicle.lon];
      const moving = vehicle.status === 'MOVING';
      const tone = vehicle.status === 'OFFLINE' ? 'danger' : vehicle.status === 'MOVING' ? '' : 'still';
      const arrow = moving && vehicle.course != null ? `style="transform:rotate(${vehicle.course}deg)"` : '';
      const icon = L.divIcon({
        className: 'leaflet-vehicle-shell',
        html: `<span class="map-vehicle-marker ${tone} ${vehicle.id === selectedId ? 'selected' : ''}"><i aria-hidden="true" ${arrow}>${moving ? '&#9650;' : '&#9679;'}</i><b>${escapeHtml(vehicle.regNo)}</b></span>`,
        iconSize: [86, 30],
        iconAnchor: [43, 15],
      });
      const text = `${vehicle.regNo}, ${STATUS_LABEL[vehicle.status]}`;
      const marker = add(L.marker(point, { icon, title: text, alt: text, keyboard: true })
        .bindPopup(`<strong>${escapeHtml(vehicle.regNo)}</strong><span>${escapeHtml(STATUS_LABEL[vehicle.status])} &middot; ${escapeHtml(formatSpeed(vehicle.speedKmh))}<br>${escapeHtml(vehicle.driverName ?? (vehicle.driverTag ? `Tag ${vehicle.driverTag}` : 'No driver tag'))}<br>Last record ${escapeHtml(formatDateTime(vehicle.deviceTime))}</span>`));
      marker.on('click', () => select.current?.(vehicle.id));
      bounds.extend(point);
    }

    // Fit once per content key, so live updates do not keep moving a map the user has panned.
    const key = String(fitKey ?? 'default');
    if (bounds.isValid() && fitted.current !== key) {
      fitted.current = key;
      map.fitBounds(bounds, { padding: [42, 42], maxZoom: path ? 15 : 12, animate: false });
    }
    setTimeout(() => map.invalidateSize({ pan: false }), 0);
  }, [ready, vehicles, path, events, selectedId, fitKey]);

  const located = vehicles.filter(vehicle => vehicle.lat != null).length;
  return <div className={`map real-map ${tall ? 'detail-map' : ''}`} aria-label={label} data-map-state={tiles}>
    <div ref={host} className="leaflet-host"/>
    {tiles === 'loading' && <div className="map-state"><i/>Loading map…</div>}
    {tiles === 'error' && <div className="map-state map-error"><b>Map tiles did not load</b><span>Positions are still drawn. Check the connection to the tile provider.</span></div>}
    {!path && vehicles.length > 0 && located === 0 && <div className="map-state map-empty"><b>No positions yet</b><span>None of these vehicles has sent a valid GPS fix.</span></div>}
  </div>;
}
