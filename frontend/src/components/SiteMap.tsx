import { useEffect, useRef, useState } from 'react';
import L, { type Layer, type Map as LeafletMap } from 'leaflet';
import type { LiveVehicle, Site, SiteShape } from '../api/types';
import { STATUS_LABEL } from '../lib/format';
import { createTruckLayer, watchZoom, type TruckLayer } from './vehicleMarker';

const TILE_URL: string = import.meta.env.VITE_MAP_TILE_URL || 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
const TILE_ATTRIBUTION: string = import.meta.env.VITE_MAP_TILE_ATTRIBUTION
  || '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors';
const ZIMBABWE: L.LatLngTuple = [-19.0, 29.8];

/** A site being drawn or changed: a circle with a centre, or the corners of a polygon so far. */
export type Draft = { shape: SiteShape; center: [number, number] | null; radiusM: number; points: [number, number][] };

type Props = {
  sites: Site[];
  vehicles: LiveVehicle[];
  selectedId?: number | null;
  onSelect?: (siteId: number) => void;
  /** While set, the map is in drawing mode: a click places the circle's centre or adds a corner. */
  draft?: Draft | null;
  onPick?: (lat: number, lon: number) => void;
  label: string;
};

/** The client's sites on a map, the fleet's last positions among them, and the shape being drawn. */
export function SiteMap({ sites, vehicles, selectedId, onSelect, draft, onPick, label }: Props) {
  const host = useRef<HTMLDivElement>(null);
  const mapRef = useRef<LeafletMap | null>(null);
  const layers = useRef<Layer[]>([]);
  const trucks = useRef<TruckLayer | null>(null);
  const fitted = useRef<string | null>(null);
  const pick = useRef(onPick);
  pick.current = onPick;
  const select = useRef(onSelect);
  select.current = onSelect;
  const drawing = useRef(false);
  drawing.current = draft != null;
  const [ready, setReady] = useState(false);

  useEffect(() => {
    if (!host.current || mapRef.current) return;
    const map = L.map(host.current, { zoomControl: true, scrollWheelZoom: false }).setView(ZIMBABWE, 6);
    mapRef.current = map;
    map.attributionControl.setPrefix(false);
    L.tileLayer(TILE_URL, { maxZoom: 19, attribution: TILE_ATTRIBUTION }).addTo(map);
    map.on('click', event => { if (drawing.current) pick.current?.(event.latlng.lat, event.latlng.lng); });
    const observer = new ResizeObserver(() => map.invalidateSize({ pan: false }));
    observer.observe(host.current);
    watchZoom(map, host.current);
    // No registration under the trucks here: the sites are what this map is about. It is in the tooltip.
    trucks.current = createTruckLayer(map, { label: false, tooltip: vehicle => `${vehicle.regNo} · ${STATUS_LABEL[vehicle.status]}` });
    setReady(true);
    return () => {
      observer.disconnect();
      layers.current = [];
      trucks.current = null;
      map.remove();
      mapRef.current = null;
    };
  }, []);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !ready) return;
    layers.current.forEach(layer => layer.remove());
    layers.current = [];
    const add = <T extends Layer>(layer: T): T => { layer.addTo(map); layers.current.push(layer); return layer; };
    const all = L.latLngBounds([]);
    let chosen: L.LatLngBounds | null = null;

    for (const site of sites) {
      const selected = site.id === selectedId;
      // While a shape is being drawn the saved sites step back, and the one being changed is not drawn twice.
      if (draft && selected) continue;
      const style = { color: selected ? '#183b9f' : '#2450c8', weight: selected ? 3 : 2, opacity: draft ? 0.45 : 0.9,
        fillColor: '#2450c8', fillOpacity: selected ? 0.22 : 0.1, interactive: !draft };
      const shape = site.shape === 'CIRCLE' && site.centerLat != null && site.centerLon != null
        ? L.circle([site.centerLat, site.centerLon], { ...style, radius: site.radiusM ?? 0 })
        : site.points ? L.polygon(site.points, style) : null;
      if (!shape) continue;
      add(shape);
      shape.bindTooltip(site.name, { sticky: true });
      shape.on('click', () => select.current?.(site.id));
      const bounds = shape.getBounds();
      all.extend(bounds);
      if (selected) chosen = bounds;
    }

    if (draft) {
      const style = { color: '#a96f08', weight: 3, fillColor: '#a96f08', fillOpacity: 0.16, interactive: false };
      if (draft.shape === 'CIRCLE' && draft.center) {
        add(L.circle(draft.center, { ...style, radius: draft.radiusM }));
        add(L.circleMarker(draft.center, { radius: 4, color: '#a96f08', fillColor: '#a96f08', fillOpacity: 1, interactive: false }));
      }
      if (draft.shape === 'POLYGON') {
        if (draft.points.length >= 3) add(L.polygon(draft.points, style));
        else if (draft.points.length === 2) add(L.polyline(draft.points, style));
        draft.points.forEach((point, index) => add(L.circleMarker(point, { radius: 5, color: '#ffffff', weight: 2, fillColor: '#a96f08', fillOpacity: 1, interactive: false })
          .bindTooltip(String(index + 1), { permanent: true, direction: 'top', className: 'corner-number' })));
      }
    }

    // Fit when the selection changes, not on every live update or every corner added.
    const key = draft ? `draft:${selectedId ?? 'new'}` : `site:${selectedId ?? 'all'}:${sites.length}`;
    if (fitted.current !== key) {
      const target = chosen ?? (all.isValid() ? all : null);
      if (target && !(draft && selectedId == null)) {
        fitted.current = key;
        map.fitBounds(target, { padding: [48, 48], maxZoom: 16, animate: false });
      } else if (draft || sites.length === 0) {
        fitted.current = key;
      }
    }
    setTimeout(() => map.invalidateSize({ pan: false }), 0);
  }, [ready, sites, selectedId, draft]);

  // The fleet follows the live stream on its own, so an update every few seconds does not draw the sites again.
  // While a shape is being drawn the trucks let clicks through to the map.
  const drawingNow = draft != null;
  useEffect(() => {
    if (ready) trucks.current?.sync(vehicles, null, !drawingNow);
  }, [ready, vehicles, drawingNow]);

  return <div className={`map real-map site-map ${draft ? 'drawing' : ''}`} aria-label={label}>
    <div ref={host} className="leaflet-host"/>
    {draft && <div className="map-hint" role="status">{draft.shape === 'CIRCLE'
      ? (draft.center ? 'Click again to move the centre' : 'Click the map where the centre of the site is')
      : draft.points.length < 3 ? `Click the corners of the site in order (${draft.points.length} of at least 3)` : `${draft.points.length} corners · click to add another`}</div>}
  </div>;
}
