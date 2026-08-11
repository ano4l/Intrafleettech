import type {
  Feature,
  FeatureCollection,
  LineString,
  Point,
  Position,
} from "geojson";

export type RouteRisk = "nominal" | "watch" | "critical";
export type DemoRoute = {
  id: string;
  tripId: string;
  corridor: "N1" | "N3" | "N4" | "Regional";
  origin: string;
  destination: string;
  distanceKm: number;
  plannedMinutes: number;
  vehicleId: string;
  status: string;
  risk: RouteRisk;
  adherence: number;
  progress: number;
  geometry: LineString;
  stops: FeatureCollection<Point>;
  deviation?: LineString;
};
const stop = (
  coordinates: Position,
  name: string,
  type: string,
  sequence: number,
): Feature<Point> => ({
  type: "Feature",
  geometry: { type: "Point", coordinates },
  properties: { name, type, sequence },
});

// Checked-in deterministic demo geometry. These coordinates follow the named
// South African road corridors; no routing or geocoding API is called at runtime.
export const demoRoutes: DemoRoute[] = [
  {
    id: "city-deep-durban",
    tripId: "RT-N3-0842",
    corridor: "N3",
    origin: "City Deep, Johannesburg",
    destination: "Durban distribution hub",
    distanceKm: 574,
    plannedMinutes: 430,
    vehicleId: "FP-2847",
    status: "In transit",
    risk: "watch",
    adherence: 96.2,
    progress: 68,
    geometry: {
      type: "LineString",
      coordinates: [
        [28.055, -26.225],
        [28.176, -26.334],
        [28.289, -26.501],
        [28.357, -26.657],
        [28.425, -26.89],
        [28.443, -27.244],
        [28.35, -27.64],
        [28.166, -28.126],
        [28.25, -28.285],
        [28.82, -28.29],
        [29.12, -28.46],
        [29.13, -28.69],
        [29.59, -28.86],
        [29.96, -29.01],
        [30.25, -29.2],
        [30.54, -29.46],
        [30.73, -29.7],
        [31.02, -29.86],
      ],
    },
    stops: {
      type: "FeatureCollection",
      features: [
        stop([28.055, -26.225], "City Deep dispatch", "Depot", 1),
        stop([28.357, -26.657], "Heidelberg checkpoint", "Checkpoint", 2),
        stop([29.13, -28.69], "Harrismith service stop", "Service", 3),
        stop([30.25, -29.2], "Mooi River checkpoint", "Checkpoint", 4),
        stop([31.02, -29.86], "Durban distribution hub", "Depot", 5),
      ],
    },
  },
  {
    id: "johannesburg-pretoria",
    tripId: "RT-N1-0528",
    corridor: "N1",
    origin: "Johannesburg",
    destination: "Pretoria",
    distanceKm: 64,
    plannedMinutes: 58,
    vehicleId: "FP-2256",
    status: "Idle",
    risk: "nominal",
    adherence: 99.4,
    progress: 14,
    geometry: {
      type: "LineString",
      coordinates: [
        [28.047, -26.204],
        [28.036, -26.145],
        [28.059, -26.085],
        [28.093, -26.024],
        [28.117, -25.956],
        [28.145, -25.894],
        [28.188, -25.825],
        [28.226, -25.755],
        [28.237, -25.702],
      ],
    },
    stops: {
      type: "FeatureCollection",
      features: [
        stop([28.047, -26.204], "Johannesburg operations centre", "Depot", 1),
        stop([28.117, -25.956], "Midrand interchange", "Checkpoint", 2),
        stop([28.237, -25.702], "Pretoria depot", "Depot", 3),
      ],
    },
  },
  {
    id: "pretoria-polokwane",
    tripId: "RT-N1-0619",
    corridor: "N1",
    origin: "Pretoria",
    destination: "Polokwane",
    distanceKm: 263,
    plannedMinutes: 195,
    vehicleId: "FP-1082",
    status: "In transit",
    risk: "nominal",
    adherence: 99.1,
    progress: 42,
    geometry: {
      type: "LineString",
      coordinates: [
        [28.237, -25.702],
        [28.213, -25.58],
        [28.195, -25.43],
        [28.236, -25.25],
        [28.284, -25.07],
        [28.37, -24.89],
        [28.45, -24.68],
        [28.65, -24.45],
        [28.83, -24.18],
        [29.08, -23.9],
      ],
    },
    stops: {
      type: "FeatureCollection",
      features: [
        stop([28.237, -25.702], "Pretoria depot", "Depot", 1),
        stop([28.284, -25.07], "Kranskop checkpoint", "Checkpoint", 2),
        stop([28.65, -24.45], "Mokopane service stop", "Service", 3),
        stop([29.08, -23.9], "Polokwane staging", "Depot", 4),
      ],
    },
  },
  {
    id: "pretoria-mbombela",
    tripId: "RT-N4-0337",
    corridor: "N4",
    origin: "Pretoria",
    destination: "Mbombela",
    distanceKm: 319,
    plannedMinutes: 230,
    vehicleId: "FP-1754",
    status: "In transit",
    risk: "watch",
    adherence: 97.8,
    progress: 38,
    geometry: {
      type: "LineString",
      coordinates: [
        [28.237, -25.702],
        [28.53, -25.76],
        [28.84, -25.82],
        [29.16, -25.78],
        [29.43, -25.77],
        [29.69, -25.76],
        [29.96, -25.78],
        [30.15, -25.74],
        [30.33, -25.62],
        [30.53, -25.47],
        [30.77, -25.47],
      ],
    },
    stops: {
      type: "FeatureCollection",
      features: [
        stop([28.237, -25.702], "Pretoria depot", "Depot", 1),
        stop([29.16, -25.78], "Middelburg checkpoint", "Checkpoint", 2),
        stop([30.15, -25.74], "Belfast roadworks gate", "Checkpoint", 3),
        stop([30.77, -25.47], "Mbombela hub", "Depot", 4),
      ],
    },
  },
  {
    id: "durban-regional-loop",
    tripId: "RT-N2-0441",
    corridor: "Regional",
    origin: "Durban hub",
    destination: "Durban hub",
    distanceKm: 181,
    plannedMinutes: 270,
    vehicleId: "FP-3391",
    status: "Attention",
    risk: "critical",
    adherence: 88.4,
    progress: 74,
    geometry: {
      type: "LineString",
      coordinates: [
        [31.02, -29.86],
        [31.01, -29.74],
        [31.06, -29.61],
        [31.11, -29.48],
        [31.08, -29.38],
        [31.0, -29.5],
        [30.93, -29.61],
        [30.89, -29.73],
        [30.93, -29.82],
        [31.02, -29.86],
      ],
    },
    deviation: {
      type: "LineString",
      coordinates: [
        [30.98, -29.64],
        [30.92, -29.61],
        [30.88, -29.58],
      ],
    },
    stops: {
      type: "FeatureCollection",
      features: [
        stop([31.02, -29.86], "Durban distribution hub", "Depot", 1),
        stop([31.06, -29.61], "Umhlanga delivery", "Customer", 2),
        stop([31.08, -29.38], "Ballito checkpoint", "Checkpoint", 3),
        stop([30.89, -29.73], "Pinetown delivery", "Customer", 4),
        stop([31.02, -29.86], "Durban return gate", "Depot", 5),
      ],
    },
  },
];
export const routeForVehicle = (vehicleId: string) =>
  vehicleId === "FP-4910"
    ? demoRoutes[4]
    : (demoRoutes.find((r) => r.vehicleId === vehicleId) ?? demoRoutes[0]);
export function pointAlong(line: LineString, progress: number): Position {
  const c = line.coordinates;
  const ls = c
    .slice(1)
    .map((p, i) => Math.hypot(p[0] - c[i][0], p[1] - c[i][1]));
  const target =
    ls.reduce((s, l) => s + l, 0) * Math.max(0, Math.min(1, progress / 100));
  let elapsed = 0;
  for (let i = 0; i < ls.length; i++) {
    if (elapsed + ls[i] >= target) {
      const ratio = (target - elapsed) / ls[i];
      return [
        c[i][0] + (c[i + 1][0] - c[i][0]) * ratio,
        c[i][1] + (c[i + 1][1] - c[i][1]) * ratio,
      ];
    }
    elapsed += ls[i];
  }
  return c[c.length - 1];
}
export const routesFeatureCollection = (
  routes: DemoRoute[],
): FeatureCollection<LineString> => ({
  type: "FeatureCollection",
  features: routes.map((route) => ({
    type: "Feature",
    geometry: route.geometry,
    properties: {
      id: route.id,
      tripId: route.tripId,
      vehicleId: route.vehicleId,
      risk: route.risk,
    },
  })),
});
