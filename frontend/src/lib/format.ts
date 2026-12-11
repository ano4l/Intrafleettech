import type { AlertAudience, AlertKind, AlertRule, EventType, FleetAlert, FleetEvent, VehicleStatus } from '../api/types';

/** The pilot's clients work in Central Africa Time (UTC+2, no daylight saving). */
export const ZONE = 'Africa/Harare';
export const ZONE_LABEL = 'CAT';

const time = new Intl.DateTimeFormat('en-GB', { timeZone: ZONE, hour: '2-digit', minute: '2-digit', hour12: false });
const timeSeconds = new Intl.DateTimeFormat('en-GB', { timeZone: ZONE, hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
const day = new Intl.DateTimeFormat('en-GB', { timeZone: ZONE, day: '2-digit', month: 'short' });
const dayLong = new Intl.DateTimeFormat('en-GB', { timeZone: ZONE, day: '2-digit', month: 'short', year: 'numeric' });
const isoDay = new Intl.DateTimeFormat('en-CA', { timeZone: ZONE, year: 'numeric', month: '2-digit', day: '2-digit' });

export const formatTime = (value: string | Date) => time.format(new Date(value));
export const formatClock = (value: string | Date) => timeSeconds.format(new Date(value));
export const formatDay = (value: string | Date) => dayLong.format(new Date(value));

/** "14:05" for today, "09 Dec 14:05" otherwise. */
export function formatDateTime(value: string | null | undefined): string {
  if (!value) return 'Never';
  const date = new Date(value);
  return isoDay.format(date) === isoDay.format(new Date()) ? time.format(date) : `${day.format(date)} ${time.format(date)}`;
}

/** "5 min ago", "3 h ago", "2 days ago". */
export function formatAgo(value: string | null | undefined, now = Date.now()): string {
  if (!value) return 'never';
  const seconds = Math.max(0, Math.round((now - Date.parse(value)) / 1000));
  if (seconds < 60) return `${seconds} s ago`;
  if (seconds < 3_600) return `${Math.round(seconds / 60)} min ago`;
  if (seconds < 172_800) return `${Math.round(seconds / 3_600)} h ago`;
  return `${Math.round(seconds / 86_400)} days ago`;
}

export function formatDuration(seconds: number): string {
  const total = Math.max(0, Math.round(seconds));
  const hours = Math.floor(total / 3_600);
  const minutes = Math.floor((total % 3_600) / 60);
  if (hours) return `${hours} h ${String(minutes).padStart(2, '0')} min`;
  if (minutes) return `${minutes} min`;
  return `${total} s`;
}

export const secondsBetween = (from: string, to: string) => (Date.parse(to) - Date.parse(from)) / 1000;

export function formatDistance(metres: number): string {
  if (metres < 1_000) return `${Math.round(metres)} m`;
  return `${(metres / 1_000).toFixed(metres < 100_000 ? 1 : 0)} km`;
}

export const formatSpeed = (kmh: number | null | undefined) => (kmh == null ? 'No reading' : `${Math.round(kmh)} km/h`);

export const formatPlace = (lat: number | null, lon: number | null) =>
  lat == null || lon == null ? 'No position' : `${lat.toFixed(4)}, ${lon.toFixed(4)}`;

/** Local day (CAT) as YYYY-MM-DD, for date inputs. */
export const localDay = (date = new Date()) => isoDay.format(date);

/** The instant a CAT day starts, as ISO. CAT is UTC+2 all year. */
export const dayStartIso = (yyyyMmDd: string) => new Date(`${yyyyMmDd}T00:00:00+02:00`).toISOString();

export const STATUS_LABEL: Record<VehicleStatus, string> = {
  MOVING: 'Moving',
  IDLING: 'Idling',
  PARKED: 'Parked',
  OFFLINE: 'Offline',
  NO_GPS: 'No GPS',
  NO_DATA: 'No data yet',
  NO_TRACKER: 'No tracker',
};

export const STATUS_TONE: Record<VehicleStatus, 'healthy' | 'warning' | 'critical' | 'blue' | 'neutral'> = {
  MOVING: 'blue',
  IDLING: 'warning',
  PARKED: 'healthy',
  OFFLINE: 'critical',
  NO_GPS: 'warning',
  NO_DATA: 'neutral',
  NO_TRACKER: 'neutral',
};

export const EVENT_LABEL: Record<EventType, string> = {
  OVERSPEED: 'Overspeed',
  DEVICE_OVERSPEED: 'Overspeed (tracker)',
  HARSH_ACCELERATION: 'Harsh acceleration',
  HARSH_BRAKING: 'Harsh braking',
  HARSH_CORNERING: 'Harsh cornering',
  UNKNOWN_TAG: 'Unknown driver tag',
  NO_DRIVER_TAG: 'Trip without driver tag',
  POWER_UNPLUG: 'Tracker unplugged',
  OFFLINE: 'Tracker offline',
};

export const EVENT_TYPES = Object.keys(EVENT_LABEL) as EventType[];

export const eventTone = (type: EventType): 'critical' | 'warning' | 'neutral' =>
  type === 'POWER_UNPLUG' || type === 'OVERSPEED' || type === 'DEVICE_OVERSPEED'
    ? 'critical'
    : type === 'OFFLINE' || type.startsWith('HARSH')
      ? 'warning'
      : 'neutral';

/** What the event's own data says, in one line. Only fields the backend sends. */
export function eventEvidence(event: FleetEvent): string {
  const p = event.payload ?? {};
  const parts: string[] = [];
  if (typeof p.maxSpeedKmh === 'number') parts.push(`${Math.round(p.maxSpeedKmh)} km/h`);
  if (typeof p.limitKmh === 'number') parts.push(`limit ${p.limitKmh} km/h`);
  if (typeof p.durationS === 'number') parts.push(`for ${formatDuration(p.durationS)}`);
  if (typeof p.tag === 'string') parts.push(`tag ${p.tag}`);
  if (p.deviceReported === true) parts.push('also reported by the tracker');
  if (!parts.length && event.endTime && event.endTime !== event.startTime) {
    parts.push(`for ${formatDuration(secondsBetween(event.startTime, event.endTime))}`);
  }
  if (!parts.length && event.type === 'OFFLINE' && !event.endTime) parts.push('still silent');
  return parts.join(' · ');
}

/** "1 trip", "3 trips". */
export const count = (n: number, one: string, many = `${one}s`) => `${n.toLocaleString('en-GB')} ${n === 1 ? one : many}`;

export const initials = (name: string) =>
  name
    .split(/\s+/)
    .map(word => word.replace(/[^\p{L}\p{N}]/gu, ''))
    .filter(Boolean)
    .slice(0, 2)
    .map(word => word[0]!.toUpperCase())
    .join('') || '?';

export const SITE_LABEL = {
  DEPOT: 'Depot', CUSTOMER: 'Customer', FUEL: 'Fuel station', BORDER: 'Border post', RESTRICTED: 'Restricted area', OTHER: 'Other',
} as const;

/** "1,234 km": whole kilometres with thousands separators, for report tables. */
export const formatKm = (metres: number) => `${Math.round(metres / 1_000).toLocaleString('en-GB')} km`;

/** "12 h 05 min" also beyond a day: report durations add up over many days. */
export const formatHours = (seconds: number) => {
  const minutes = Math.round(Math.max(0, seconds) / 60);
  return minutes < 60 ? `${minutes} min` : `${Math.floor(minutes / 60).toLocaleString('en-GB')} h ${String(minutes % 60).padStart(2, '0')} min`;
};

/** A calendar day "2026-12-09" as "09 Dec" (no time zone involved: it is already a local day). */
export function formatIsoDay(yyyyMmDd: string, withYear = false): string {
  const [year, month, dayOfMonth] = yyyyMmDd.split('-').map(Number);
  const names = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  return `${String(dayOfMonth).padStart(2, '0')} ${names[(month ?? 1) - 1]}${withYear ? ` ${year}` : ''}`;
}

export const ALERT_LABEL: Record<AlertKind, string> = {
  SITE_ARRIVAL: 'Arrives at a site',
  SITE_DEPARTURE: 'Leaves a site',
  OVERSPEED: 'Goes over the speed limit',
  HARSH_DRIVING: 'Harsh acceleration, braking or cornering',
  TRACKER_SILENT: 'Tracker goes silent',
  POWER_UNPLUG: 'Tracker power is disconnected',
  DRIVER_TAG: 'Unknown or missing driver tag',
};
export const ALERT_KINDS = Object.keys(ALERT_LABEL) as AlertKind[];
export const SITE_ALERTS: AlertKind[] = ['SITE_ARRIVAL', 'SITE_DEPARTURE'];

export const AUDIENCE_LABEL: Record<AlertAudience, string> = {
  EVERYONE: 'Everyone',
  DISPATCH: 'Administrators and dispatchers',
  ADMINS: 'Administrators',
  ME: 'Only me',
};

export const alertTone = (kind: AlertKind): 'critical' | 'warning' | 'blue' =>
  kind === 'OVERSPEED' || kind === 'POWER_UNPLUG' ? 'critical' : kind === 'SITE_ARRIVAL' || kind === 'SITE_DEPARTURE' ? 'blue' : 'warning';

/** An alert in words: what happened, and one line of what is known about it. */
export function alertText(alert: FleetAlert): { title: string; detail: string } {
  const d = alert.data;
  const who = d.vehicle;
  const by = d.driver ? `Driver ${d.driver}` : '';
  const join = (...parts: string[]) => parts.filter(Boolean).join(' · ');
  switch (alert.kind) {
    case 'SITE_ARRIVAL':
      return { title: `${who} arrived at ${d.site}`, detail: d.vehicleName ?? '' };
    case 'SITE_DEPARTURE':
      return { title: `${who} left ${d.site}`, detail: d.staySeconds != null ? `After ${formatDuration(d.staySeconds)} there` : '' };
    case 'OVERSPEED': {
      const speed = d.speedKmh != null ? `${Math.round(d.speedKmh)} km/h` : '';
      const limit = d.limitKmh != null ? `in a ${d.limitKmh} km/h limit` : d.eventType === 'DEVICE_OVERSPEED' ? 'reported by the tracker' : '';
      return { title: `${who} went over the speed limit`, detail: join([speed, limit].filter(Boolean).join(' '), by) };
    }
    case 'HARSH_DRIVING':
      return {
        title: `${who}: ${(d.eventType ? EVENT_LABEL[d.eventType] : 'Harsh driving').toLowerCase()}`,
        detail: join(d.speedKmh != null ? `At ${Math.round(d.speedKmh)} km/h` : '', by),
      };
    case 'TRACKER_SILENT':
      return { title: `${who}: the tracker has gone silent`, detail: `Last record ${formatDateTime(alert.occurredAt)}` };
    case 'POWER_UNPLUG':
      return { title: `${who}: tracker power disconnected`, detail: by };
    case 'DRIVER_TAG':
      return d.eventType === 'NO_DRIVER_TAG'
        ? { title: `${who}: a trip with no driver tag`, detail: d.tripStart ? `Trip started ${formatDateTime(d.tripStart)}` : '' }
        : { title: `${who}: unknown driver tag`, detail: d.tag ? `Tag ${d.tag}` : '' };
  }
}

/** A rule in words: "Arrives at a site · Harare depot · AFH 4821". */
export function ruleText(rule: AlertRule): string {
  const parts = [ALERT_LABEL[rule.kind]];
  if (rule.kind === 'SITE_ARRIVAL' || rule.kind === 'SITE_DEPARTURE') {
    parts.push(rule.geofenceName ? `${rule.geofenceName}${rule.siteRemoved ? ' (removed)' : ''}` : 'any site');
  }
  parts.push(rule.regNo ?? 'any vehicle');
  return parts.join(' · ');
}
