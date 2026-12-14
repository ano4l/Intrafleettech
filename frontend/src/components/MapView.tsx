import { useEffect, useRef, useState } from 'react';
import L, { type Layer, type Map as LeafletMap } from 'leaflet';
import type { FleetEvent, LiveVehicle, PathPoint } from '../api/types';
import { EVENT_LABEL, STATUS_LABEL, eventEvidence, formatDateTime, formatSpeed } from '../lib/format';
import { MAP_KEY, createTruckLayer, escapeHtml, watchZoom, type TruckLayer } from './vehicleMarker';

// Tiles: set VITE_MAP_TILE_URL (and VITE_MAP_TILE_ATTRIBUTION) to the commercial provider chosen for production
// (progress.md decision O-5). The OpenStreetMap default is for development only: its tile servers are not for
// production traffic.
const TILE_URL: string = import.meta.env.VITE_MAP_TILE_URL || 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
const TILE_ATTRIBUTION: string = import.meta.env.VITE_MAP_TILE_ATTRIBUTION
  || '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors';
const ZIMBABWE: L.LatLngTuple = [-19.0, 29.8];
const ROUTE = { color: '#244fc7', weight: 4, opacity: 0.9 };
/** The most positions the live end of a path is drawn from before the oldest are dropped. */
const TAIL_MAX = 2000;

// One empty list for "none given", so that a parent drawing itself again does not look like new content.
const NO_VEHICLES: LiveVehicle[] = [];
const NO_EVENTS: FleetEvent[] = [];

const truckPopup = (vehicle: LiveVehicle) =>
  `<strong>${escapeHtml(vehicle.regNo)}</strong><span>${escapeHtml(STATUS_LABEL[vehicle.status])} &middot; ${escapeHtml(formatSpeed(vehicle.speedKmh))}<br>${escapeHtml(vehicle.driverName ?? (vehicle.driverTag ? `Tag ${vehicle.driverTag}` : 'No driver tag'))}<br>Last record ${escapeHtml(formatDateTime(vehicle.deviceTime))}</span>`;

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

export function MapView({ vehicles = NO_VEHICLES, path, events = NO_EVENTS, selectedId, onSelect, fitKey, tall = false, label }: Props) {
  const host = useRef<HTMLDivElement>(null);
  const mapRef = useRef<LeafletMap | null>(null);
  // What is drawn once per path (the line, its start, the events on it) and what follows the live stream (the trucks
  // and the mark at the end of the path) are kept apart: a live update every few seconds must not draw the path
  // again and close whatever popup is open on it.
  const layers = useRef<Layer[]>([]);
  const drawn = useRef<L.LatLngBounds>(L.latLngBounds([]));
  const trucks = useRef<TruckLayer | null>(null);
  const truckArea = useRef<L.LatLngBounds>(L.latLngBounds([]));
  const end = useRef<{ marker: L.CircleMarker; key: string } | null>(null);
  // The path is loaded once; where the one truck on it has been since then is added to its end as it reports.
  const tail = useRef<{ key: string; points: L.LatLngTuple[]; line: L.Polyline | null }>({ key: '', points: [], line: null });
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
    watchZoom(map, host.current);
    trucks.current = createTruckLayer(map, { popup: truckPopup, onSelect: id => select.current?.(id) });
    setReady(true);
    return () => {
      clearTimeout(timeout);
      observer.disconnect();
      layers.current = [];
      trucks.current = null;
      end.current = null;
      tail.current = { key: '', points: [], line: null };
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
      add(L.polyline(line, { className: 'fp-route fp-route-live', ...ROUTE }));
      line.forEach(point => bounds.extend(point));
      const first = path[0]!;
      add(L.circleMarker([first.lat, first.lon], { radius: 7, color: '#ffffff', weight: 2, fillColor: '#147a54', fillOpacity: 1 })
        .bindPopup(`<strong>Start</strong><span>${escapeHtml(formatDateTime(first.time))}</span>`));
    }

    for (const event of events) {
      if (event.lat == null || event.lon == null) continue;
      const point: L.LatLngTuple = [event.lat, event.lon];
      add(L.circleMarker(point, { radius: 8, color: '#ffffff', weight: 2, fillColor: '#d43f55', fillOpacity: 1 })
        .bindPopup(`<strong>${escapeHtml(EVENT_LABEL[event.type])}</strong><span>${escapeHtml(formatDateTime(event.startTime))}<br>${escapeHtml(eventEvidence(event))}</span>`));
      bounds.extend(point);
    }

    drawn.current = bounds;
  }, [ready, path, events]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready || !trucks.current) return;
    truckArea.current = trucks.current.sync(vehicles, selectedId);

    const last = path && path.length ? path[path.length - 1]! : null;
    const located = vehicles.filter(vehicle => vehicle.lat != null && vehicle.lon != null);

    // The end of the path is marked unless a truck is drawn too: the truck is where the path ends then.
    const key = last && located.length === 0 ? `${last.lat}|${last.lon}|${last.time}` : '';
    if (end.current && end.current.key !== key) {
      end.current.marker.remove();
      end.current = null;
    }
    if (last && key && !end.current) {
      const marker = L.circleMarker([last.lat, last.lon], { radius: 7, color: '#ffffff', weight: 2, fillColor: '#172033', fillOpacity: 1 })
        .bindPopup(`<strong>End</strong><span>${escapeHtml(formatDateTime(last.time))}</span>`).addTo(map);
      end.current = { marker, key };
    }

    // One truck on its own path: the line follows it from where the loaded path stops, so the truck never drives
    // off the end of its line. Positions reported while the page was not looking are joined by a straight line.
    const own = last && located.length === 1 ? located[0]! : null;
    const tailKey = own && last ? `${own.id}|${last.time}|${path!.length}` : '';
    if (tail.current.key !== tailKey) {
      tail.current.line?.remove();
      tail.current = { key: tailKey, points: last && tailKey ? [[last.lat, last.lon]] : [], line: null };
    }
    if (own && last && own.fixTime != null && Date.parse(own.fixTime) > Date.parse(last.time)) {
      const points = tail.current.points;
      const newest = points[points.length - 1]!;
      if (newest[0] !== own.lat || newest[1] !== own.lon) {
        points.push([own.lat!, own.lon!]);
        if (points.length > TAIL_MAX) points.splice(1, points.length - TAIL_MAX);
        if (tail.current.line) tail.current.line.setLatLngs(points);
        else tail.current.line = L.polyline(points, { className: 'fp-route fp-route-live', ...ROUTE, interactive: false }).addTo(map);
      }
    }
  }, [ready, vehicles, path, selectedId]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    // Fit once per content key, so live updates do not keep moving a map the user has panned.
    const bounds = L.latLngBounds([]);
    if (drawn.current.isValid()) bounds.extend(drawn.current);
    if (truckArea.current.isValid()) bounds.extend(truckArea.current);
    const key = String(fitKey ?? 'default');
    if (bounds.isValid() && fitted.current !== key) {
      fitted.current = key;
      map.fitBounds(bounds, { padding: [42, 42], maxZoom: path ? 15 : 12, animate: false });
    }
    setTimeout(() => map.invalidateSize({ pan: false }), 0);
  }, [ready, vehicles, path, events, fitKey]);

  const located = vehicles.filter(vehicle => vehicle.lat != null).length;
  return <div className={`map real-map ${tall ? 'detail-map' : ''}`} aria-label={label} data-map-state={tiles}>
    <div ref={host} className="leaflet-host"/>
    {!path && located > 1 && <ul className="map-key" aria-label="What the truck colours mean">
      {MAP_KEY.map(({ tone, label }) => <li key={tone}><i className={tone}/>{label}</li>)}
    </ul>}
    {tiles === 'loading' && <div className="map-state"><i/>Loading map…</div>}
    {tiles === 'error' && <div className="map-state map-error"><b>Map tiles did not load</b><span>Positions are still drawn. Check the connection to the tile provider.</span></div>}
    {!path && vehicles.length > 0 && located === 0 && <div className="map-state map-empty"><b>No positions yet</b><span>None of these vehicles has sent a valid GPS fix.</span></div>}
  </div>;
}
