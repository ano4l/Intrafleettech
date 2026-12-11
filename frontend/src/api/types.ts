// Shapes of the backend's JSON (backend/app, /api/v1). Times are ISO-8601 strings.

export type Role = 'PLATFORM_ADMIN' | 'TENANT_ADMIN' | 'DISPATCHER' | 'VIEWER';

export type User = {
  id: number;
  tenantId: number | null;
  tenantName: string | null;
  email: string;
  displayName: string;
  role: Role;
};

export type TokenPair = {
  accessToken: string;
  accessTokenExpiresAt: string;
  refreshToken: string;
  user: User;
};

export type VehicleStatus = 'MOVING' | 'IDLING' | 'PARKED' | 'OFFLINE' | 'NO_GPS' | 'NO_DATA' | 'NO_TRACKER';

export type LiveVehicle = {
  id: number;
  regNo: string;
  name: string | null;
  make: string | null;
  model: string | null;
  year: number | null;
  speedLimitKmh: number | null;
  deviceId: number | null;
  deviceModel: string | null;
  status: VehicleStatus;
  statusSince: string | null;
  lat: number | null;
  lon: number | null;
  fixTime: string | null;
  deviceTime: string | null;
  speedKmh: number | null;
  course: number | null;
  ignition: boolean | null;
  driverTag: string | null;
  driverId: number | null;
  driverName: string | null;
};

export type FleetSummary = {
  vehicles: number;
  withTracker: number;
  moving: number;
  idling: number;
  parked: number;
  offline: number;
  noGps: number;
  noData: number;
  unacknowledgedEvents: number;
  tripsToday: number;
  distanceTodayM: number;
  overspeedToday: number;
  day: string;
  generatedAt: string;
};

export type Vehicle = {
  id: number;
  regNo: string;
  name: string | null;
  make: string | null;
  model: string | null;
  year: number | null;
  speedLimitKmh: number | null;
  requiresDriverTag: boolean;
  archivedAt: string | null;
  createdAt: string;
};

export type PathPoint = {
  time: string;
  lat: number;
  lon: number;
  speedKmh: number;
  course: number | null;
  ignition: boolean | null;
};

export type Path = { from: string; to: string; bucketSeconds: number; total: number; points: PathPoint[] };

export type Trip = {
  id: number;
  vehicleId: number;
  regNo: string;
  vehicleName: string | null;
  deviceId: number;
  driverTag: string | null;
  driverId: number | null;
  driverName: string | null;
  startTime: string;
  endTime: string;
  startLat: number | null;
  startLon: number | null;
  endLat: number | null;
  endLon: number | null;
  distanceM: number;
  distanceSource: 'CAN' | 'ODOMETER' | 'GPS';
  maxSpeedKmh: number;
  idleS: number;
  status: 'OPEN' | 'CLOSED';
  trackerOffline: boolean;
};

export type EventType =
  | 'OVERSPEED'
  | 'DEVICE_OVERSPEED'
  | 'HARSH_ACCELERATION'
  | 'HARSH_BRAKING'
  | 'HARSH_CORNERING'
  | 'UNKNOWN_TAG'
  | 'NO_DRIVER_TAG'
  | 'POWER_UNPLUG'
  | 'OFFLINE';

export type FleetEvent = {
  id: number;
  type: EventType;
  vehicleId: number | null;
  deviceId: number;
  driverTag: string | null;
  driverId: number | null;
  driverName: string | null;
  startTime: string;
  endTime: string | null;
  lat: number | null;
  lon: number | null;
  payload: Record<string, unknown>;
  mergedInto: string | null;
  acknowledgedBy: number | null;
  acknowledgedAt: string | null;
};

export type TripDetail = { trip: Trip; path: Path; events: FleetEvent[] };

export type Reading = {
  name: string;
  unit: string;
  available: boolean;
  value: number | string | boolean | null;
  source: string | null;
  seenAt: string | null;
};

export type Telemetry = {
  vehicleId: number;
  deviceId: number | null;
  model: string | null;
  recordTime: string | null;
  readings: Reading[];
};

export type Driver = {
  id: number;
  name: string;
  phone: string | null;
  licenceNo: string | null;
  archivedAt: string | null;
  createdAt: string;
};

export type Tag = {
  id: number;
  tagId: string;
  driverId: number | null;
  driverName: string | null;
  firstSeen: string | null;
  lastSeen: string | null;
  createdAt: string;
};

export type ClientUser = {
  id: number;
  email: string;
  displayName: string;
  role: Exclude<Role, 'PLATFORM_ADMIN'>;
  status: 'ACTIVE' | 'DISABLED';
  lastLoginAt: string | null;
  createdAt: string;
};

// Platform staff

export type Tenant = { id: number; name: string; status: 'ACTIVE' | 'SUSPENDED'; internal: boolean; createdAt: string };

export type ClientVehicle = {
  id: number;
  regNo: string;
  name: string | null;
  make: string | null;
  model: string | null;
  year: number | null;
  speedLimitKmh: number | null;
  deviceId: number | null;
  archivedAt: string | null;
};

export type Device = {
  id: number;
  imei: string;
  model: 'FMC150' | 'FMC920';
  tenantId: number;
  vehicleId: number | null;
  simIccid: string | null;
  simMsisdn: string | null;
  status: 'STOCK' | 'ACTIVE' | 'RETIRED';
  traccarDeviceId: number | null;
  configProfile: string | null;
  lastSeen: string | null;
  lastReceivedAt: string | null;
  ignitionSource: 'AUTO' | 'IGNITION' | 'MOVEMENT';
  offlineAfterS: number | null;
  createdAt: string;
};

export type Diagnostics = {
  deviceId: number;
  imei: string;
  model: string;
  status: string;
  tenantId: number;
  tenantName: string;
  vehicleId: number | null;
  regNo: string | null;
  lastSeen: string | null;
  lastReceivedAt: string | null;
  offlineSince: string | null;
  liveStatus: string | null;
  lat: number | null;
  lon: number | null;
  fixTime: string | null;
  fixValid: boolean | null;
  satellites: number | null;
  speedKmh: number | null;
  ignition: boolean | null;
  gsmSignal: number | null;
  supplyVoltageMv: number | null;
  batteryVoltageMv: number | null;
  readings: Record<string, unknown>;
  positions24h: number;
  quarantined: number;
  readingsSeen: { key: string; firstSeen: string; lastSeen: string; sampleValue: unknown }[];
};

export type TenantSettings = Record<string, number | null>;

/** A text command sent to a tracker, and what became of it. */
export type TrackerCommand = {
  id: number;
  deviceId: number;
  userId: number | null;
  sentBy: string | null;
  command: string;
  status: 'QUEUED' | 'SENT' | 'ANSWERED' | 'NO_REPLY' | 'EXPIRED' | 'CANCELLED';
  createdAt: string;
  expiresAt: string;
  sentAt: string | null;
  response: string | null;
  respondedAt: string | null;
  note: string | null;
};

export type CommandList = {
  /** online, offline, unknown (no data for a while) or unavailable */
  connection: string;
  allowed: string[];
  commands: TrackerCommand[];
};

/** What one tracker sent in a period, counted from the stored records. */
export type BenchReport = {
  deviceId: number;
  imei: string;
  model: string;
  from: string;
  to: string;
  totals: {
    records: number; first: string | null; last: string | null; perDay: number; withFix: number;
    forwarded: number; reconciled: number; lateRecords: number;
    delayP50S: number | null; delayP95S: number | null; delayMaxS: number | null;
  };
  days: { day: string; records: number }[];
  gaps: { from: string; to: string; seconds: number }[];
  readings: { key: string; records: number; share: number; min: number | null; max: number | null; distinct: number; last: string; known: boolean }[];
  tags: { value: string; records: number; first: string; last: string }[];
  events: { eventIoId: number; key: string | null; records: number; first: string; last: string; values: string[] }[];
  quarantined: { reason: string; records: number }[];
  storage: { avgRecordBytes: number | null; tableBytes: number | null; tableRecords: number | null; tableBytesPerRecord: number | null };
};
