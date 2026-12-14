import L from 'leaflet';
import type { LiveVehicle, VehicleStatus } from '../api/types';
import { STATUS_LABEL } from '../lib/format';

export const escapeHtml = (text: string) =>
  text.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]!);

/** The marker's colour class. The colours are the ones the status has everywhere else in the application. */
const TONE: Record<VehicleStatus, 'moving' | 'idling' | 'parked' | 'offline' | 'unknown'> = {
  MOVING: 'moving',
  IDLING: 'idling',
  PARKED: 'parked',
  OFFLINE: 'offline',
  NO_GPS: 'idling',
  NO_DATA: 'unknown',
  NO_TRACKER: 'unknown',
};

/** Which truck lies on top where two overlap: the one that is doing something. */
const RANK: Record<VehicleStatus, number> = {
  MOVING: 600, IDLING: 400, NO_GPS: 400, PARKED: 200, OFFLINE: 0, NO_DATA: 0, NO_TRACKER: 0,
};

/** The statuses the map key explains, in the order of the filter above the map. */
export const MAP_KEY: { tone: string; label: string }[] = [
  { tone: 'moving', label: STATUS_LABEL.MOVING },
  { tone: 'idling', label: STATUS_LABEL.IDLING },
  { tone: 'parked', label: STATUS_LABEL.PARKED },
  { tone: 'offline', label: STATUS_LABEL.OFFLINE },
];

// A truck seen from above with its nose up, so that turning it by the tracker's course points it the way it is
// heading. The white edge keeps it apart from the map and from its own route line; the chevron ahead of the cab is
// drawn only while the vehicle is moving.
const truck = (turn: number) => `<svg viewBox="0 0 16 34" focusable="false" aria-hidden="true" style="transform:rotate(${turn}deg)">
<path class="map-truck-heading" d="M4.4 3.8 8 .9l3.6 2.9" fill="none" stroke="#fff" stroke-width="3.4" stroke-linecap="round" stroke-linejoin="round"/>
<path class="map-truck-heading" d="M4.4 3.8 8 .9l3.6 2.9" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"/>
<g fill="currentColor" stroke="#fff" stroke-width="2.2" stroke-linejoin="round" paint-order="stroke">
<rect x="6.2" y="12" width="3.6" height="3.4"/>
<rect x="3.2" y="5.4" width="9.6" height="7.8" rx="2.6"/>
<rect x="2.2" y="14.4" width="11.6" height="18.4" rx="1.4"/>
</g>
<rect x="3.2" y="5.4" width="9.6" height="7.8" rx="2.6" fill="#000" opacity=".26"/>
<rect x="4.8" y="6.6" width="6.4" height="2.2" rx="1.1" fill="#fff" opacity=".92"/>
<path d="M2.6 20.5h10.8M2.6 26.7h10.8" fill="none" stroke="#000" stroke-opacity=".2" stroke-width=".9"/>
</svg>`;

// A standing tracker reports no course or a stale one that still says how the truck was left; both are fine.
const courseOf = (vehicle: LiveVehicle) =>
  vehicle.course != null && Number.isFinite(vehicle.course) ? Math.round(vehicle.course) : 0;

const classesOf = (vehicle: LiveVehicle, selected: boolean) =>
  ['map-truck', TONE[vehicle.status], selected ? 'selected' : ''].filter(Boolean).join(' ');

const titleOf = (vehicle: LiveVehicle) => `${vehicle.regNo}, ${STATUS_LABEL[vehicle.status]}`;

function icon(vehicle: LiveVehicle, selected: boolean, label: boolean, turn: number): L.DivIcon {
  return L.divIcon({
    className: 'leaflet-vehicle-shell',
    // The truck turns inside its box, so the shadow the box casts always falls the same way and the registration
    // under it stays upright.
    html: `<span class="${classesOf(vehicle, selected)}"><span class="map-truck-body">${truck(turn)}</span>`
      + (label ? `<b>${escapeHtml(vehicle.regNo)}</b>` : '') + '</span>',
    iconSize: [34, 34],
    iconAnchor: [17, 17],
    popupAnchor: [0, -15],
    tooltipAnchor: [15, 0],
  });
}

export type TruckLayerOptions = {
  /** The registration under each truck (default yes). */
  label?: boolean;
  /** What a click on a truck shows, as HTML. */
  popup?: (vehicle: LiveVehicle) => string;
  /** What hovering over a truck shows, as text. */
  tooltip?: (vehicle: LiveVehicle) => string;
  onSelect?: (vehicleId: number) => void;
};

type Known = { marker: L.Marker; regNo: string; look: string; angle: number; popup: string | null; tooltip: string | null };

/**
 * The vehicles on a map, as small trucks in their status colour.
 *
 * <p>A truck is kept from one live update to the next and changed in place: it glides to its new position, turns
 * the short way round to its new course, and a popup opened on it stays open. Drawing every marker again on each
 * update would close the popup and lose the keyboard focus every few seconds.
 */
export function createTruckLayer(map: L.Map, options: TruckLayerOptions = {}) {
  const { label = true } = options;
  const known = new Map<number, Known>();
  let interactive = true;

  const clear = () => {
    for (const { marker } of known.values()) marker.remove();
    known.clear();
  };

  const create = (vehicle: LiveVehicle, point: L.LatLngTuple, selected: boolean, look: string): Known => {
    const angle = courseOf(vehicle);
    // With a hover tooltip of its own the truck gets no browser tooltip as well.
    const title = options.tooltip ? '' : titleOf(vehicle);
    const marker = L.marker(point, {
      icon: icon(vehicle, selected, label, angle), title, alt: title, interactive, keyboard: interactive && !!options.onSelect,
      riseOnHover: true, zIndexOffset: selected ? 2000 : RANK[vehicle.status],
    });
    const popup = options.popup?.(vehicle) ?? null;
    const tooltip = options.tooltip?.(vehicle) ?? null;
    if (popup != null) marker.bindPopup(popup);
    if (tooltip != null) marker.bindTooltip(tooltip);
    marker.on('click', () => options.onSelect?.(vehicle.id));
    marker.addTo(map);
    return { marker, regNo: vehicle.regNo, look, angle, popup, tooltip };
  };

  const update = (entry: Known, vehicle: LiveVehicle, point: L.LatLngTuple, selected: boolean, look: string) => {
    const { marker } = entry;
    // A popup that is open moves with its truck. It must not drag the map along: the user may be looking elsewhere.
    const bubble = marker.getPopup();
    const autoPan = bubble?.options.autoPan;
    if (bubble) bubble.options.autoPan = false;
    marker.setLatLng(point);
    const popup = options.popup?.(vehicle) ?? null;
    if (popup != null && popup !== entry.popup) marker.setPopupContent(popup);
    if (bubble) bubble.options.autoPan = autoPan;
    entry.popup = popup;
    const tooltip = options.tooltip?.(vehicle) ?? null;
    if (tooltip != null && tooltip !== entry.tooltip) marker.setTooltipContent(tooltip);
    entry.tooltip = tooltip;

    if (entry.look === look) return;
    entry.look = look;
    // The short way round: from 350 degrees to 10 is a turn of 20, not of 340 backwards.
    entry.angle += ((courseOf(vehicle) - entry.angle) % 360 + 540) % 360 - 180;
    const title = options.tooltip ? '' : titleOf(vehicle);
    marker.options.title = title;
    marker.options.alt = title;
    marker.setZIndexOffset(selected ? 2000 : RANK[vehicle.status]);
    const element = marker.getElement();
    const shape = element?.querySelector<HTMLElement>('.map-truck');
    const drawing = element?.querySelector<SVGElement>('svg');
    if (element && shape && drawing) {
      element.title = title;
      shape.className = classesOf(vehicle, selected);
      drawing.style.transform = `rotate(${entry.angle}deg)`;
    } else {
      marker.setIcon(icon(vehicle, selected, label, entry.angle));
    }
  };

  return {
    /**
     * Brings the trucks in line with the fleet as it is now.
     *
     * @return the area the located vehicles cover (not valid when there are none)
     */
    sync(vehicles: LiveVehicle[], selectedId?: number | null, clickable = true): L.LatLngBounds {
      if (clickable !== interactive) {
        clear();
        interactive = clickable;
      }
      const bounds = L.latLngBounds([]);
      const seen = new Set<number>();
      for (const vehicle of vehicles) {
        if (vehicle.lat == null || vehicle.lon == null) continue;
        const point: L.LatLngTuple = [vehicle.lat, vehicle.lon];
        const selected = vehicle.id === selectedId;
        const look = `${vehicle.status}|${courseOf(vehicle)}|${selected}`;
        const entry = known.get(vehicle.id);
        if (entry && entry.regNo === vehicle.regNo) {
          update(entry, vehicle, point, selected, look);
        } else {
          entry?.marker.remove();
          known.set(vehicle.id, create(vehicle, point, selected, look));
        }
        seen.add(vehicle.id);
        bounds.extend(point);
      }
      for (const [id, { marker }] of known) {
        if (!seen.has(id)) {
          marker.remove();
          known.delete(id);
        }
      }
      return bounds;
    },
    clear,
  };
}

export type TruckLayer = ReturnType<typeof createTruckLayer>;

/**
 * Keeps the map's own classes in step with its zoom: `far` when the whole country is in view (trucks are drawn
 * smaller and without their registration), and `glide` except while the map zooms, when Leaflet moves every marker
 * at once and none may lag behind.
 */
export function watchZoom(map: L.Map, element: HTMLElement, farBelow = 7): void {
  const far = () => element.classList.toggle('far', map.getZoom() < farBelow);
  map.on('zoomstart', () => element.classList.remove('glide'));
  map.on('zoomend', () => {
    far();
    requestAnimationFrame(() => element.classList.add('glide'));
  });
  far();
  element.classList.add('glide');
}
